package com.zyd.game.gameserver.compat;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.protobuf.support.Message;

import java.util.Collections;
import java.util.Objects;

/**
 * {@link PbResponseSender} 的<b>引擎实现</b>：把消息交给 {@code ServerContext#sendCmdPbResponse}
 * （引擎按 cmd 查下行类型并组帧）。
 *
 * <h2>为什么直接传，不做转换</h2>
 * 业务拼的是 {@code protobuf-support} 的 {@code Message}（字段名 → 值），引擎的响应构造
 * （{@code CmdPbMessageMapping.newResponseFrom}）也是按字段名 {@code putAll} 到下行类型上 ——
 * 两边同一套类型、同一套字段契约，中间不需要再搬一次。
 * 早先这里做的是「外部消息 → 自有消息」的逐字段拷贝，那层拷贝已随外部协议层一起删掉。
 *
 * <p><b>并发</b>：无状态（只持 {@code ServerContext}），线程安全由上下文实现保证。
 */
public final class EnginePbResponseSender implements PbResponseSender {

    private final ServerContext server;

    private EnginePbResponseSender(ServerContext server) {
        this.server = Objects.requireNonNull(server, "server");
    }

    /** 生产入口：绑到引擎上下文（组合根在自有引擎启动后调）。 */
    public static EnginePbResponseSender of(ServerContext server) {
        return new EnginePbResponseSender(server);
    }

    @Override
    public void send(String cmd, Message message, SessionIdentifier target) {
        server.sendCmdPbResponse(cmd, message, Collections.singletonList(target));
    }
}
