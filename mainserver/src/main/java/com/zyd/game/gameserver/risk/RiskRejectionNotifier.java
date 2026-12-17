package com.zyd.game.gameserver.risk;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.cmd.CmdUtil;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.risk.RiskLevel;

/**
 * <b>风控拒绝回包</b>：门禁或限频拦下一条请求时，给客户端回一个结果码。
 *
 * <h2>为什么回包放在业务侧</h2>
 * 守卫（{@link RiskGuard}）只做判断，不拼消息：结果码与字段属于协议，必须由认识协议的一侧写。
 * 本类就是那个出口，装配时作为 {@link RiskGuard.RejectionNotifier} 注入。
 *
 * <h2>回什么码</h2>
 * 限频与门禁都对客户端表现为「现在不能做，稍后重试」，统一用
 * {@link ResultCode#THROTTLED}（{@code 服务暂不可用，请稍候重试}）。不暴露「你被风控了」的细节：
 * 告诉脚本作者具体是哪条规则，等于教他绕过。
 *
 * <h2>fail-open</h2>
 * 回包失败只记 WARN：请求本身已经被拒绝，回包丢了不该再抛。
 *
 * <p><b>并发</b>：无状态。
 */
public final class RiskRejectionNotifier implements RiskGuard.RejectionNotifier {

    /** 客户端看到的结果码（与具体规则无关，统一「稍后重试」）。 */
    static final ResultConst RESULT_CODE = ResultConst.SERVICE_UNAVAILABLE;

    private final ServerContext server;

    public RiskRejectionNotifier(ServerContext server) {
        this.server = server;
    }

    @Override
    public void reject(String cmd, Session session, RiskLevel level) {
        if (session == null || cmd == null) {
            return;
        }
        try {
            Message response = Message.create();
            response.putInt("resultConst", RESULT_CODE.getId());
            CmdUtil.sendCmdPbResponse(server, cmd, response, session);
        } catch (RuntimeException e) {
            EngineLogger.defaultLog.warn("<RiskRejectionNotifier> 回包失败 cmd={} level={}", cmd, level, e);
        }
    }

    /** 结果码的可读名（日志与用例）。 */
    enum ResultCode {
        THROTTLED
    }
}
