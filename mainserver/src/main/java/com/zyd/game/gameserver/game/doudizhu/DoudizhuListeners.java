package com.zyd.game.gameserver.game.doudizhu;

import com.zyd.game.gameserver.module.doudizhu.DoudizhuCommands;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;

/**
 * <b>斗地主游戏内命令入口</b>：{@code 3_0} 叫分、{@code 3_1} 出牌、{@code 3_2} 过牌、{@code 3_3} 提示。
 * 每个命令只做协议入口，路由、负载编码与回包由 {@link DoudizhuCommandService} 统一处理。
 */
@CommandClass(CommandType.GAMEPLAY)
public final class DoudizhuListeners {

    private final DoudizhuCommandService commands;

    public DoudizhuListeners(ServerContext server) {
        this.commands = new DoudizhuCommandService(server);
    }

    /** 叫分（{@code 3_0}）。 */
    @ListenCmdPbRequest(DoudizhuCommands.BID)
    public void handleBid(String cmd, Message requestMsg, Session session) {
        commands.execute(DoudizhuCommands.BID, DoudizhuCommands.BID_RESP, requestMsg, session);
    }

    /** 出牌（{@code 3_1}）。 */
    @ListenCmdPbRequest(DoudizhuCommands.PLAY)
    public void handlePlay(String cmd, Message requestMsg, Session session) {
        commands.execute(DoudizhuCommands.PLAY, DoudizhuCommands.PLAY_RESP, requestMsg, session);
    }

    /** 过牌（{@code 3_2}）。 */
    @ListenCmdPbRequest(DoudizhuCommands.PASS)
    public void handlePass(String cmd, Message requestMsg, Session session) {
        commands.execute(DoudizhuCommands.PASS, DoudizhuCommands.PASS_RESP, requestMsg, session);
    }

    /** 提示（{@code 3_3}）：插件另发 {@code 3_3 HintResp}，这里的回执只是确认收到。 */
    @ListenCmdPbRequest(DoudizhuCommands.HINT)
    public void handleHint(String cmd, Message requestMsg, Session session) {
        commands.execute(DoudizhuCommands.HINT, DoudizhuCommands.HINT_RESP, requestMsg, session);
    }
}
