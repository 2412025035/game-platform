package com.zyd.game.gameserver.admin;

import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.engine.handler.admin.AdminResultCode;
import com.zyd.game.gameserver.warzone.WarZoneRuntime;
import com.zyd.game.gameserver.warzone.WarZoneStatus;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.misc.warzone.sync.Readiness;

/**
 * {@code warzone_status}：把「战区现在是什么状态」拼成一段可读文本回给 GM 工具。
 *
 * <p><b>为什么需要它</b>：活动起不来时，运维要回答的第一个问题是「本地到底有没有这一期」。
 * 没有这条命令，只能靠翻日志里的 {@code warzone.game.refresh} 事件，而日志可能已经滚动掉了。
 *
 * <p><b>它只读</b>：远端修订号 / 最新版本 / 此刻生效版本 / 本地就绪与刷新计数。
 * <b>人工发布不在这里</b> —— 写路径要带操作者与 {@code expectedRevision}，走发布进程里的同一个入口；
 * 从游戏服的会话通道发布等于给「谁能改战区」开了第二个口子。
 *
 * <p><b>为什么远端三项会抛</b>：它们是真 RPC。传输故障必须显示成「查询失败」，
 * 不能折成「未发布」—— 后者会让运维去等发布，而实际要修的是网络。所以这里显式 catch 并回
 * {@link AdminResultCode#EXCEPTION}，消息里带原因。
 *
 * <p><b>为什么状态源是 {@code Supplier} 而不是直接取静态单例</b>：用例要能在没有 gRPC、没有引擎的
 * 情况下钉住「未启用 / 已启用 / 查询失败」三条分支的文本形状。
 *
 * <p><b>并发</b>：无状态（只持有不可变的 {@code Supplier}）；不同会话的 lane 会并行调用它。
 */
class AdminHandler_WarZoneStatus extends AdminHandler {

    /** 命令名。写成常量而不是散在表里：用例与文档都按它找。 */
    static final String COMMAND = "warzone_status";

    private final Supplier<Optional<WarZoneStatus>> statusSource;

    AdminHandler_WarZoneStatus(String description) {
        this(description, WarZoneRuntime::current);
    }

    /** 用例注入替身用。 */
    AdminHandler_WarZoneStatus(String description, Supplier<Optional<WarZoneStatus>> statusSource) {
        super(description);
        this.statusSource = Objects.requireNonNull(statusSource, "statusSource");
    }

    @Override
    public void handleEvent(AdminRequestEvent event) {
        Optional<WarZoneStatus> status = statusSource.get();
        if (status.isEmpty()) {
            sendAdminResponse(AdminResultCode.SUCCESS, "\n"
                    + "warzone.enabled:false\n"
                    + "warzone.hint:未配置 -Dcom.zyd.game.warzone.gameConfigPath（默认关闭），"
                    + "或模块启动失败（查启动日志里的 ERROR）\n", event.session);
            return;
        }
        long now = System.currentTimeMillis();
        WarZoneStatus view = status.get();
        try {
            StringBuilder sb = new StringBuilder(384).append('\n');
            sb.append("warzone.enabled:true\n");
            sb.append("warzone.purpose:").append(view.purpose()).append('\n');
            sb.append("warzone.remoteRevision:").append(view.revision()).append('\n');
            appendSnapshot(sb, "warzone.latest", view.latest());
            appendSnapshot(sb, "warzone.effective", view.effectiveAt(now));
            Readiness readiness = view.readiness(now);
            sb.append("warzone.localReady:").append(readiness.ready()).append('\n');
            sb.append("warzone.localStatus:").append(readiness.status()).append('\n');
            if (!readiness.ready()) {
                // 只在没就绪时给原因：就绪时 describe() 是一句「ok」，没有信息量。
                sb.append("warzone.localReason:").append(readiness.describe()).append('\n');
            }
            sb.append("warzone.localLoadedVersion:").append(view.loadedVersion()).append('\n');
            sb.append("warzone.localRefreshCount:").append(view.refreshCount()).append('\n');
            sb.append("warzone.localFailedRefreshCount:").append(view.failedRefreshCount()).append('\n');
            sendAdminResponse(AdminResultCode.SUCCESS, sb.toString(), event.session);
        } catch (RuntimeException e) {
            sendAdminResponse(AdminResultCode.EXCEPTION,
                    "warzone 查询失败（发布服务不可达？）：" + e.getClass().getSimpleName() + " - "
                            + e.getMessage() + "\n", event.session);
        }
    }

    private static void appendSnapshot(StringBuilder sb, String prefix, Optional<WarZoneSnapshot> snapshot) {
        if (snapshot.isEmpty()) {
            sb.append(prefix).append(":none\n");
            return;
        }
        WarZoneSnapshot value = snapshot.get();
        sb.append(prefix).append("Version:").append(value.snapshotVersion()).append('\n');
        sb.append(prefix).append("PeriodKey:").append(value.periodKey()).append('\n');
        sb.append(prefix).append("Window:[").append(value.effectiveFromMs()).append(',')
                .append(value.effectiveToMs()).append(")\n");
        sb.append(prefix).append("Digest:").append(value.digest()).append('\n');
    }
}
