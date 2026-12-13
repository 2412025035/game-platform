package com.zyd.game.gameserver.user.mail;

import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.user.item.ItemSnapshot;
import com.zyd.game.gameserver.user.item.UserItemRuntime;
import com.zyd.game.gameserver.user.item.UserItemService;
import com.zyd.game.gameserver.zone.ZoneService;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>玩家邮箱扩展</b>（玩家侧 cmd 90_2_*：列表 / 标记已读 / 领取）：装邮箱库连接与
 * {@link MailboxService}，登记到 {@link MailboxRuntime}。
 *
 * <p><b>命令监听器 {@link MailListeners} 不在这里</b>：三条命令总要注册 —— 邮箱不可用时要回
 * {@code status=mailDisabled}，而不是让引擎报「cmd 映射不存在」（那看起来像配置错误）。
 * 监听器由 {@code UserExtension} 注册，本扩展只装邮箱服务。
 *
 * <p><b>init 必须在物品装配之后</b>（yaml 中位于 {@code ItemStoreExtension} 之后即满足）：领取要发物品，
 * {@link MailboxService} 构造时捕获 {@link UserItemRuntime} 的写服务与余额快照的
 * {@code flushOwner}（跨模式提交屏障：先刷余额快照、再标已领）。
 *
 * <p><b>失败方向是「回 mailDisabled」，不是启动失败</b>：邮箱只是玩家资产的一条入口，它起不来时
 * 登录、战区、跨服、GM 直发都还能用。所以这里显式 catch 并记 ERROR +
 * {@link MailboxRuntime#markDisabled(String)} —— 玩家侧 mailDisabled 回包里的原因只有这里能写，
 * 引擎记的 {@code extension init error} 替代不了它。
 *
 * <p><b>destroy 顺序</b>：先 {@link MailboxRuntime#uninstall()}（命令立刻拿到「不可用」，
 * 不会有在途领取踩到已关闭的池），再关池。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用。
 */
public final class MailboxExtension extends Extension {

    /** 邮箱库连接（{@code null} = 未配置，或配了但物品写服务不可用）；与 MailboxService 同生命周期。 */
    private MailStoreConfig mailStoreConfig;

    /** 全服模板只读连接；失败只影响广播，不影响普通邮件。 */
    private MailBroadcastConfig broadcastConfig;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public MailboxExtension(int id) {
        super(id);
    }

    @Override
    public void init() {
        try {
            MailStoreConfig config = MailStoreConfig.loadConfigured(
                    ZoneService.instance::getUserDbRouteTable).orElse(null);
            if (config == null) {
                MailboxRuntime.markDisabled("未配置邮箱库（-D" + MailStoreConfig.CONFIG_PATH_PROPERTY + "）");
                EngineLogger.defaultLog.info("<MailboxExtension> 邮箱未启用：{}",
                        MailboxRuntime.unavailableReason().orElse(""));
                return;
            }
            UserItemService itemService = UserItemRuntime.service().orElse(null);
            SnapshotStore<Long, ItemSnapshot> snapshots = UserItemRuntime.snapshotStore().orElse(null);
            if (itemService == null || snapshots == null) {
                // 配了邮箱库却没有物品写服务：池白开一次就关掉，不留一个没人用的连接池。
                config.close();
                MailboxRuntime.markDisabled("物品写服务不可用（领取要发物品）："
                        + UserItemRuntime.unavailableReason().orElse("原因未知"));
                EngineLogger.defaultLog.info("<MailboxExtension> 邮箱未启用：{}",
                        MailboxRuntime.unavailableReason().orElse(""));
                return;
            }
            mailStoreConfig = config;
            MailboxService mailbox = new MailboxService(config.store(), itemService,
                    snapshots::flushOwner);
            MailboxRuntime.install(mailbox);
            installBroadcast(config, itemService, snapshots);
            EngineLogger.defaultLog.info("<MailboxExtension> 邮箱已启用（玩家侧 cmd {} / {} / {}："
                            + "列表 / 标记已读 / 领取；指定玩家走 RPC，全服模板懒状态）",
                    MailListeners.CMD_LIST, MailListeners.CMD_READ, MailListeners.CMD_CLAIM);
        } catch (RuntimeException e) {
            MailboxRuntime.markDisabled("邮箱启动失败：" + e.getMessage());
            EngineLogger.defaultLog.error("<MailboxExtension> 邮箱启动失败，玩家侧邮件命令会回 mailDisabled"
                    + "（登录、物品与 GM 直发不受影响）：{}", e.getMessage(), e);
        }
    }

    private void installBroadcast(MailStoreConfig mailConfig, UserItemService itemService,
                                  SnapshotStore<Long, ItemSnapshot> snapshots) {
        try {
            MailBroadcastConfig config = MailBroadcastConfig.loadConfigured().orElse(null);
            if (config == null) {
                EngineLogger.defaultLog.info("<MailboxExtension> 全服邮件模板读侧未配置，普通邮件继续可用");
                return;
            }
            broadcastConfig = config;
            var states = new ShardedBroadcastStateStore(new ZoneUserShardRouter(
                    ZoneService.instance::getUserDbRouteTable,
                    com.zyd.game.gameserver.db.runtime.DbManager.getInstance()::asSqlExecutor,
                    "mail_broadcast_state"));
            MailboxRuntime.installBroadcast(new BroadcastMailboxService(config.store(), states,
                    itemService, snapshots::flushOwner, MailboxService.defaultSerialRunnerForExtension(),
                    System::currentTimeMillis, MailBroadcastConfig::registerTimeMs));
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.error("<MailboxExtension> 全服邮件模板读侧启动失败；普通邮件继续可用：{}",
                    e.getMessage(), e);
        }
    }

    @Override
    public void destroy() {
        MailboxRuntime.uninstall();
        MailBroadcastConfig broadcast = broadcastConfig;
        broadcastConfig = null;
        if (broadcast != null) {
            broadcast.close();
        }
        MailStoreConfig config = mailStoreConfig;
        mailStoreConfig = null;
        if (config != null) {
            // 异常交给引擎记日志，不挡其它扩展关闭。
            config.close();
        }
    }
}
