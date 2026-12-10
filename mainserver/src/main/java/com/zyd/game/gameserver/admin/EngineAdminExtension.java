package com.zyd.game.gameserver.admin;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.AdminRequestEvent;
import com.zyd.game.gameserver.compat.EngineAdminSupport;

/**
 * 管理通道在<b>自有引擎</b>上的入口：与外部引擎的 {@code AdminExtension}（已随外部引擎路径删除）一一对应。
 *
 * <p><b>它只做两件事</b>：
 * <ol>
 *   <li>{@code init()} 里把 {@link AdminHandler} 的引擎侧能力换成自有实现
 *       （回包走 {@code AdminResponse}、计数走 {@code TransportManager}），然后建命令表；</li>
 *   <li>订阅 {@link AdminRequestEvent}，交给 {@link AdminCommandDispatcher}。</li>
 * </ol>
 *
 * <p><b>顺序要求：先装能力、再建命令表</b>。反过来的话，{@code init()} 期间若有命令到达
 * （理论上不会，但 {@code init} 会调各 handler 的 {@code init()}，将来可能有人在那里回包），
 * 应答会走外部门面 → 自有引擎下 NPE。
 *
 * <p><b>引擎自己已经处理了哪几条命令</b>：{@code shutdown} / {@code stop} /
 * {@code reload_ip_block_file} / {@code reload_ip_white_file} / {@code reload_proto} 由
 * {@code AdminMessageHandler} 直接处理并回包，<b>不会</b>投到事件总线 —— 所以本扩展的命令表里
 * 没有它们（外部引擎那边也没有，那些命令在外部侧是引擎自己处理的）。
 *
 * <p><b>失败语义</b>：装能力的方法只允许一次，重复安装抛 {@code IllegalStateException}；
 * 引擎的 {@code Extension#_executeOnce} 会把它记成 {@code extension init error} 并继续启动 ——
 * 也就是说「装两次」不会让进程起不来，但命令表会被跳过，表现为所有管理命令回
 * {@code UNSUPPORT_COMMAND}。所以配置里只放一个本扩展。
 *
 * <p><b>并发</b>：{@code init()}/{@code destroy()} 在引擎生命周期线程上单次调用；
 * 订阅回调在会话 lane 上按会话串行执行。
 */
public final class EngineAdminExtension extends Extension {

    private ServerContext serverContext;

    /** 运行时引擎（拿 {@code TransportManager} 用）：{@code ServerContext} 的实现就是它。 */
    private GameServerEngine engine;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是 {@code getDeclaredConstructor(int.class)}。
     */
    public EngineAdminExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof GameServerEngine) {
            this.engine = (GameServerEngine) server;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        if (serverContext == null || engine == null) {
            // 明确失败：少装能力时管理命令会全部回 UNSUPPORT_COMMAND 或直接 NPE，
            // 而启动日志里看起来一切正常 —— 比启动期失败难查得多。
            throw new IllegalStateException("<EngineAdminExtension> 未拿到引擎上下文，无法安装管理通道能力");
        }
        AdminHandler.installAdminSupport(EngineAdminSupport.of(serverContext, engine.getTransportManager()));
        AdminCommandDispatcher.init();
        EngineLogger.defaultLog.info("<EngineAdminExtension> 管理通道已就绪，共 {} 条命令", AdminCommandDispatcher.HANDLERS.size());
    }

    @Override
    public void destroy() {
        AdminCommandDispatcher.destroy();
    }

    /** 管理请求：引擎的 {@code AdminMessageHandler} 校验身份后把事件投到会话公共总线。 */
    @Subscribe
    public void onAdminRequest(AdminRequestEvent event) {
        AdminCommandDispatcher.dispatch(event);
    }
}
