package com.zyd.game.gameserver.game.doudizhu;

import com.zyd.game.gameserver.module.doudizhu.DoudizhuCommands;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.module.room.RoomGameCommandService;
import com.zyd.game.protobuf.support.Message;

/** 斗地主命令投递服务：把共用房间命令流程与斗地主响应描述符绑定在一起。 */
final class DoudizhuCommandService {

    private final RoomGameCommandService commands;

    DoudizhuCommandService(ServerContext server) {
        this.commands = new RoomGameCommandService(server, "DoudizhuListeners");
    }

    void execute(String gameCmd, String responseMessage, Message requestMsg, Session session) {
        commands.execute(gameCmd, DoudizhuCommands.class.getPackageName() + "." + responseMessage, requestMsg, session);
    }
}
