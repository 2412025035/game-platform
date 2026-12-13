package com.zyd.game.gameserver.user.mail;

import java.util.Optional;

import com.zyd.game.gameserver.user.item.UserItemRuntime;

/**
 * <b>邮箱读写的进程级持有者</b>：启动期由 {@code MailboxExtension} 装，关闭期拆。
 *
 * <h2>为什么需要它，而不是把 {@link MailboxService} 直接塞进监听器</h2>
 * 监听器在 {@code init()} 里注册，而邮箱「能不能用」要等两个独立配置都读完才知道：
 * <ul>
 *   <li><b>存到哪</b> —— {@link MailStoreConfig#CONFIG_PATH_PROPERTY}（玩家分片 {@code user_z<originZoneId>}）；</li>
 *   <li><b>物品怎么发</b> —— {@link UserItemRuntime}（物品库 + JSONL 物品定义）。
 *       领取要发物品，缺它就只能在玩家点「领取」那一刻炸。</li>
 * </ul>
 * 所以「监听器总是注册、服务可能不可用」是<b>有意的</b>：不可用时回
 * {@code status=mailDisabled}（可解释的部署状态），而不是让引擎报「cmd 映射不存在」
 * （那看起来像配置错误）。
 *
 * <h2>为什么还要记一个「为什么没装」</h2>
 * 只有 {@code service == null} 这一条事实回答不了「缺什么」：可能是没配邮箱库，
 * 也可能是配了邮箱库但物品写服务不可用（那时装不上 —— 领取必须发物品）。
 * 两种情况的处置完全不同（前者找 DBA 建库，后者配物品库或 JSONL），
 * 所以由安装方用 {@link #markDisabled(String)} 写下原因，排障时直接读到。
 *
 * <p><b>顺序依赖</b>：{@link #install} 必须在 {@link UserItemRuntime#install} 之后调用 ——
 * 服务对象已经捕获了物品写服务。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在启动与关闭线程上各一次，读路径无锁。
 * 重复安装抛 —— 与引擎「同一进程只能启动一次」同一条判据。
 */
public final class MailboxRuntime {

    private static final String DEFAULT_DISABLED_REASON =
            "未配置邮箱库（-D" + MailStoreConfig.CONFIG_PATH_PROPERTY + "）";

    private static volatile MailboxService service;

    private static volatile BroadcastMailboxService broadcastService;

    private static volatile String disabledReason = DEFAULT_DISABLED_REASON;

    private MailboxRuntime() {
    }

    /**
     * 安装（启动链调用一次）。
     *
     * @param mailboxService 已装配的服务
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过
     */
    public static void install(MailboxService mailboxService) {
        if (mailboxService == null) {
            throw new IllegalArgumentException("mailboxService 不能为 null：没配邮箱库就不要安装");
        }
        if (service != null) {
            throw new IllegalStateException("<MailboxRuntime> 已经安装过：邮箱服务是进程级单例，"
                    + "重复安装说明有人绕过了 MailboxExtension 的生命周期");
        }
        service = mailboxService;
        disabledReason = "";
    }

    /**
     * 记下「为什么没装」（安装方调用；只在未安装时生效）。
     *
     * @param reason 人读原因（含要配哪一个 {@code -D}）
     */
    public static void markDisabled(String reason) {
        if (service == null && reason != null && !reason.isBlank()) {
            disabledReason = reason;
        }
    }

    /** 安装广播模板读侧；失败时不影响普通邮件。 */
    public static void installBroadcast(BroadcastMailboxService broadcast) {
        broadcastService = broadcast;
    }

    public static Optional<BroadcastMailboxService> broadcastService() {
        return Optional.ofNullable(broadcastService);
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        service = null;
        broadcastService = null;
        disabledReason = DEFAULT_DISABLED_REASON;
    }

    /** @return 服务；<b>不可用时为空</b>，原因见 {@link #unavailableReason()} */
    public static Optional<MailboxService> service() {
        return unavailableReason().isPresent() ? Optional.empty() : Optional.of(service);
    }

    /** 是否可用（= 邮箱库已配 + 物品写服务可用）。 */
    public static boolean isAvailable() {
        return unavailableReason().isEmpty();
    }

    /**
     * 不可用的原因（人读，含要配哪一个 {@code -D}）；可用时为空。
     *
     * <p>它同时用于启动日志与排障：只写「不可用」而不写「缺什么」，下一个人还得回来读代码。
     */
    public static Optional<String> unavailableReason() {
        if (service == null) {
            return Optional.of(disabledReason);
        }
        // 装上了之后物品写服务仍可能在关闭期被拆（stopPeerService 先拆它）：
        // 那时同一时刻返回「可用」会让一次并发领取走到 NPE，所以这条也要报。
        return UserItemRuntime.unavailableReason()
                .map(reason -> "物品写服务不可用（领取要发物品）：" + reason);
    }

    /**
     * 取服务，取不到时抛出带原因的异常。
     *
     * <p>只给「不该在不可用状态下被调用」的路径用（测试与探针）；
     * 生产路径一律用 {@link #service()}，以便回一个可解释的状态而不是异常。
     */
    public static MailboxService requireService() {
        return service().orElseThrow(() -> new IllegalStateException(
                "<MailboxRuntime> 邮箱不可用：" + unavailableReason().orElse("原因未知")));
    }
}
