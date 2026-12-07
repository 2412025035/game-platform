package com.zyd.game.rpc.warzone.consumer;

import com.zyd.game.base.util.LogLevel;
import com.zyd.game.base.util.LogSink;
import com.zyd.game.base.util.Logs;
import com.zyd.game.misc.warzone.WarZone;
import com.zyd.game.misc.warzone.WarZoneRef;
import com.zyd.game.misc.warzone.WarZoneSnapshot;
import com.zyd.game.rpc.warzone.WarZoneQueryClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * <b>跨服角色的组合根</b>：启动时<b>固定一个版本</b>，之后所有路由都带着这个版本号走。
 *
 * <p><b>为什么必须固定</b>：跨服进程可能同时服务两个活动实例，而这两个实例各自钉了不同版本
 * （一个按周一开局、一个按周四开局）。「当前版本」这个词在这里没有意义 ——
 * 只有「这条消息用的是哪个版本」。所以 {@link #route(int)} 的返回值里带版本号，
 * {@link #verifyVersion(long)} 用来拒绝错版本的消息。
 *
 * <p><b>版本不符时拒绝而不是自动跟随</b>：自动跟随会让「上半场按 A 版本匹配、下半场按 B 版本发奖」
 * 变得可能，而两边都不会报错。任务书 §8.5：「版本不符明确拒绝或按固定版本处理」。
 *
 * <p><b>为什么不刷新</b>：跨服一旦按某个版本开局，就不该在运行中换版本 ——
 * 那正是上面那条「同一活动跨版本」的来源。要换版本就重启角色，那是一个可见的决定。
 *
 * <p><b>它不持有连接</b>：{@link WarZoneQueryClient} 由调用方创建/关闭，构造完成后本类
 * 与网络无关（快照是不可变对象），所以它<b>不实现</b> {@code AutoCloseable}。
 *
 * <p><b>并发</b>：构造后不可变，可跨线程共享。
 */
public final class WarZoneCrossServerRole {

    public static final String EVENT_PINNED = "warzone.crossserver.pinned";

    public static final String EVENT_VERSION_MISMATCH = "warzone.crossserver.version.mismatch";

    private final String purpose;
    private final WarZoneSnapshot snapshot;

    private WarZoneCrossServerRole(String purpose, WarZoneSnapshot snapshot) {
        this.purpose = purpose;
        this.snapshot = snapshot;
    }

    /**
     * 按固定版本启动。
     *
     * @param client          数据来源（只在构造时用一次）
     * @param purpose         用途
     * @param snapshotVersion 要固定的版本号
     * @param logSink         日志出口（钉版本这件事必须留痕：事后核对「跨服当时用的哪一版」只能靠它）
     * @throws IllegalStateException 该版本不存在 / 该用途从未发布过。
     *         <b>不退化成「用最新版本」</b> —— 那会让「按版本启动」变成「按当前启动」
     */
    public static WarZoneCrossServerRole pin(WarZoneQueryClient client, String purpose, long snapshotVersion,
                                             LogSink logSink) {
        Objects.requireNonNull(client, "client");
        Objects.requireNonNull(logSink, "logSink");
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalArgumentException("purpose 不能为空");
        }
        if (snapshotVersion <= 0) {
            throw new IllegalArgumentException("snapshotVersion 必须为正（0 = 由存储分配，不是可钉的版本）："
                    + snapshotVersion);
        }
        WarZoneQueryClient.SnapshotReply reply = client.snapshotOfVersion(purpose, snapshotVersion);
        if (!reply.ok()) {
            throw new IllegalStateException("用途 " + purpose + " 的版本 " + snapshotVersion
                    + " 无法钉死（status=" + reply.status() + "）：" + reply.message()
                    + "。跨服不能退化成「用最新版本」，否则按版本启动会变成按当前启动");
        }
        WarZoneSnapshot snapshot = Objects.requireNonNull(reply.snapshot(),
                "服务端回了 status=OK 却没有快照：协议或实现漂移了");
        logSink.log(LogLevel.INFO, EVENT_PINNED, Logs.fields(
                "purpose", purpose,
                "snapshotVersion", snapshot.snapshotVersion(),
                "periodKey", snapshot.periodKey(),
                "effectiveFromMs", snapshot.effectiveFromMs(),
                "effectiveToMs", snapshot.effectiveToMs(),
                "digest", snapshot.digest(),
                "memberCount", snapshot.warZones().size()));
        return new WarZoneCrossServerRole(purpose, snapshot);
    }

    /** 固定的版本号。 */
    public long snapshotVersion() {
        return snapshot.snapshotVersion();
    }

    /** 固定版本的周期键（日志 / 工单里定位「哪一期」）。 */
    public String periodKey() {
        return snapshot.periodKey();
    }

    /** 固定版本的摘要（跨进程比对用；不符就是两侧数据不同，见任务书 §8.5）。 */
    public String digest() {
        return snapshot.digest();
    }

    /** 全部成员 zoneId（升序）。 */
    public List<Integer> members() {
        List<Integer> all = new ArrayList<>();
        for (WarZone warZone : snapshot.warZones()) {
            all.addAll(warZone.zoneIds());
        }
        all.sort(Integer::compare);
        return all;
    }

    /** 某个战区的成员；不存在时返回空列表（跨服按战区广播时「没有成员」是合法结果）。 */
    public List<Integer> membersOf(WarZoneRef ref) {
        WarZone warZone = snapshot.warZone(ref);
        return warZone == null ? List.of() : warZone.zoneIds();
    }

    /**
     * 路由：某个服该去哪个战区，<b>连同所用版本一起返回</b>。
     *
     * @return 路由结果；该服被排除时 {@code ref} 为 {@code null}（调用方必须显式处理「无归属」）
     */
    public Route route(int zoneId) {
        return new Route(snapshot.snapshotVersion(), snapshot.warZoneOf(zoneId));
    }

    /**
     * 校验一条消息携带的版本与本角色固定的版本是否一致。
     *
     * @throws IllegalStateException 不一致（带上两个版本号，便于定位是哪一侧拿错了）
     */
    public void verifyVersion(long messageSnapshotVersion) {
        if (messageSnapshotVersion != snapshot.snapshotVersion()) {
            throw new IllegalStateException("版本不符：消息带 " + messageSnapshotVersion
                    + "，本跨服角色钉死 " + snapshot.snapshotVersion()
                    + "（跨服不能自动跟随新版本，否则同一活动会跨版本）");
        }
    }

    /**
     * 与 {@link #verifyVersion(long)} 相同，但**先记一条日志再抛** —— 给「消息入口」用。
     *
     * <p>为什么不直接让调用方 try/catch 自己记：入口处的 catch 一旦写成
     * {@code catch (Exception e) { log(e); }}，就会把「版本不符」与「网络故障」混成同一条告警；
     * 而这两件事的处置完全不同（前者要拒这条消息，后者要重连）。所以判别与留痕放在同一处。
     */
    public void verifyVersion(long messageSnapshotVersion, LogSink logSink) {
        Objects.requireNonNull(logSink, "logSink");
        try {
            verifyVersion(messageSnapshotVersion);
        } catch (IllegalStateException e) {
            logSink.log(LogLevel.WARN, EVENT_VERSION_MISMATCH, Logs.fields(
                    "purpose", purpose,
                    "messageSnapshotVersion", messageSnapshotVersion,
                    "pinnedSnapshotVersion", snapshot.snapshotVersion(),
                    "reason", e.getMessage()));
            throw e;
        }
    }

    /**
     * 一条路由结果：<b>版本 + 战区</b>。
     *
     * @param snapshotVersion 计算这条路由所用的版本（业务侧必须原样带回去，见 §8.5）
     * @param ref             战区身份；{@code null} = 该服被排除
     */
    public record Route(long snapshotVersion, WarZoneRef ref) {

        /** 该服被排除在任何战区之外（合法结果，不是错误）。 */
        public boolean excluded() {
            return ref == null;
        }
    }
}
