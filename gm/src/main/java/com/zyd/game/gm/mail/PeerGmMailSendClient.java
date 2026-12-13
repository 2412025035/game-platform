package com.zyd.game.gm.mail;

import java.util.Map;

import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;

/** 每次调用新建短连接，与 GM 物品 RPC 客户端同一取舍。 */
public final class PeerGmMailSendClient implements GmMailSendClient {

    private final String host;
    private final int port;
    private final long deadlineMs;
    private final String token;
    private final MailSendCodec codec = new MailSendCodec();

    public PeerGmMailSendClient(String host, int port, long deadlineMs, String token) {
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("host 不能为空");
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalArgumentException("port 非法：" + port);
        }
        if (deadlineMs <= 0) {
            throw new IllegalArgumentException("deadlineMs 必须为正");
        }
        this.host = host;
        this.port = port;
        this.deadlineMs = deadlineMs;
        this.token = token == null ? "" : token.trim();
    }

    @Override
    public MailSendReply send(MailSendRequest request) {
        Map<String, String> context = token.isEmpty() ? Map.of() : Map.of("token", token);
        PeerCallReply reply;
        try (PeerCallClient client = PeerCallClient.connect(host, port, deadlineMs)) {
            reply = client.call(MailSendCalls.OPERATION, context,
                    codec.encodeRequest(new Object[] {request}));
        } catch (Exception e) {
            throw new GmMailSendUnknownException("连不上或等待游戏服应答失败：" + e.getMessage()
                    + "；请求可能已执行，请按原 requestKey 重试", e);
        }
        if (!reply.ok()) {
            if (reply.status() == PeerStatus.FAILED) {
                throw new GmMailSendUnknownException("游戏服执行邮件投递时失败：" + reply.message()
                        + "；结果未知，请按原 requestKey 重试", null);
            }
            return MailSendReply.rejected("PEER_REJECTED",
                    reply.status() + " " + reply.reason() + " " + reply.message());
        }
        return (MailSendReply) codec.decodeReply(reply.payload());
    }
}
