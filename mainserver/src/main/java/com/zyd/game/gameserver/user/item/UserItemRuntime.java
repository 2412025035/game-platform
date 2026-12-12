package com.zyd.game.gameserver.user.item;

import java.util.Optional;

import com.zyd.game.gameserver.config.tables.ConfigTablesInitial;
import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>物品写服务的进程级持有者</b>：启动期由 {@code EngineRuntimeExtension} 装，关闭期拆。
 *
 * <h2>什么时候「可用」</h2>
 * 写物品要同时知道两件事，缺一个就只能在运行期炸：
 * <ul>
 *   <li><b>存到哪</b> —— 物品库配置（{@link ItemStoreConfig#CONFIG_PATH_PROPERTY}）；</li>
 *   <li><b>上限与启停从哪来</b> —— 内容表产物（{@code com.zyd.game.configDir}）里的
 *       {@code currency} / {@code stuff}。没有它，{@code UserItemService} 第一次查定义就会抛
 *       「还没有装载」。</li>
 * </ul>
 * 所以 {@link #service()} 只在<b>两者都在</b>时返回实例；缺哪一个由
 * {@link #unavailableReason()} 说清楚（启动日志与排障都读它）。
 *
 * <h2>写入口在哪里</h2>
 * 写入口是互调操作 {@code user.item.grant}（{@code PeerItemGrantOperation}），
 * 由 {@code EngineRuntimeExtension} 在<b>本类可用时</b>登记；不可用时不登记 —— 对端拿到
 * {@code UNSUPPORTED}（= 这个部署没有写入口），而不是 {@code ITEM_SERVICE_NOT_AVAILABLE}
 * （= 部署故障、值得重试）。命令身份（{@code changeSetId}）由调用方生成并携带，
 * 服务端只校验形态与判重（见 {@code ItemChangeContext.of}）。
 *
 * <p>GM 侧的受理状态机（ACCEPTED/PROCESSING/COMMITTED…）与权限判断仍未做 ——
 * 它们属于 {@code gm} 模块，不在本类范围内。
 *
 * <p><b>并发</b>：{@code volatile} 字段；安装/拆除在启动与关闭线程上各一次，读路径无锁。
 * 重复安装抛 —— 与引擎「同一进程只能启动一次」同一条判据。
 */
public final class UserItemRuntime {

    private static volatile UserItemService service;

    /** 与 {@link #service} 共用同一命令记录存储的兑换编排；只在生产装配时一并安装。 */
    private static volatile UserItemExchangeService exchangeService;

    /** 与 {@link #service} 同源的物品仓储（快照模式）；读快照操作与邮箱的 flushOwner 都从它取。 */
    private static volatile SnapshotItemStore itemStore;

    private UserItemRuntime() {
    }

    /**
     * 安装（启动链调用一次）。
     *
     * <p><b>没有「同步刷库口」了</b>（2026-11-30 用户定）：GM 发放与游戏内写入走同一个节奏
     * （游戏服的 write-behind 周期任务），不再有一条「回 COMMITTED 前先落盘」的旁路。
     *
     * @param userItemService 已装配的服务（物品库必须已建好）
     * @throws IllegalArgumentException 为 null
     * @throws IllegalStateException    已经装过
     */
    public static void install(UserItemService userItemService) {
        install(userItemService, null, null);
    }

    /**
     * @param exchangeService 兑换编排；生产必须传入，且其 catalog / itemService / commandStore
     *                        必须与 {@code userItemService} 同源。测试或只用发放的旧调用可传 null。
     * @param itemStore       物品仓储（与 {@code userItemService} 同源装配）；读快照操作与邮箱领取的
     *                        跨模式提交屏障（{@code flushOwner}）都从它取，测试可传 null。
     */
    public static void install(UserItemService userItemService,
                               UserItemExchangeService exchangeService,
                               SnapshotItemStore itemStore) {
        if (userItemService == null) {
            throw new IllegalArgumentException("userItemService 不能为 null：没配物品库就不要安装");
        }
        if (service != null) {
            throw new IllegalStateException("<UserItemRuntime> 已经安装过：物品写服务是进程级单例，"
                    + "重复安装说明有人绕过了 EngineRuntimeExtension 的生命周期");
        }
        service = userItemService;
        UserItemRuntime.exchangeService = exchangeService;
        UserItemRuntime.itemStore = itemStore;
    }

    /** 拆除（幂等）。 */
    public static void uninstall() {
        service = null;
        exchangeService = null;
        itemStore = null;
    }

    /**
     * 取写服务。
     *
     * @return 服务；<b>不可用时为空</b>（缺物品库或缺物品定义），原因见 {@link #unavailableReason()}
     */
    public static Optional<UserItemService> service() {
        return unavailableReason().isPresent() ? Optional.empty() : Optional.of(service);
    }

    /** 兑换编排；物品写服务不可用或未装配兑换时为空。 */
    public static Optional<UserItemExchangeService> exchangeService() {
        return unavailableReason().isPresent() || exchangeService == null
                ? Optional.empty() : Optional.of(exchangeService);
    }

    /** 物品仓储（读快照操作用）；未装配时为空。<b>不受物品定义（catalog）是否加载影响</b>。 */
    public static Optional<ItemStore> itemStore() {
        SnapshotItemStore store = itemStore;
        return store == null ? Optional.empty() : Optional.of(store);
    }

    /** 余额快照缓存（邮箱领取的提交屏障 {@code flushOwner} 由它提供）；未装配时为空。 */
    public static Optional<SnapshotStore<Long, ItemSnapshot>> snapshotStore() {
        SnapshotItemStore store = itemStore;
        return store == null ? Optional.empty() : Optional.of(store.snapshots());
    }

    /** 是否可用（= 有物品库 + JSONL 配置已装载）。 */
    public static boolean isAvailable() {
        return unavailableReason().isEmpty();
    }

    /**
     * 不可用的原因（人读，含要改哪个 {@code -D}）；可用时为空。
     *
     * <p>它同时用于启动日志与排障：只写「不可用」而不写「缺什么」，下一个人还得回来读代码。
     */
    public static Optional<String> unavailableReason() {
        if (service == null) {
            return Optional.of("未配置物品库（-D" + ItemStoreConfig.CONFIG_PATH_PROPERTY + "）");
        }
        if (!CurrencyCatalog.isLoaded() || !StuffCatalog.isLoaded()) {
            return Optional.of("未配置内容表产物（-D" + ConfigTablesInitial.CONFIG_DIR_PROPERTY
                    + "），没有物品定义（上限与启停）");
        }
        return Optional.empty();
    }
}
