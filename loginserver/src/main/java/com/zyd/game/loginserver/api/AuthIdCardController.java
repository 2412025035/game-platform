package com.zyd.game.loginserver.api;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.Optional;

/**
 * 单个环境的实名处理器：账号只从一次性 idCardTicket 获得。HTTP 路由见 {@link LoginGatewayController}。
 */
public class AuthIdCardController {

    private final IdCardTicketStore ticketStore;
    private final IdCardService idCardService;
    private final RateLimiter rateLimiter;
    private final AuditLog auditLog;
    private final LoginProperties properties;

    public AuthIdCardController(IdCardTicketStore ticketStore, IdCardService idCardService,
                                RateLimiter rateLimiter, AuditLog auditLog, LoginProperties properties) {
        this.ticketStore = ticketStore;
        this.idCardService = idCardService;
        this.rateLimiter = rateLimiter;
        this.auditLog = auditLog;
        this.properties = properties;
    }

    public AuthIdCardApiRequest.Result authIdCard(AuthIdCardApiRequest request,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体必填");
        }
        Optional<Long> accountId;
        try {
            accountId = ticketStore.consume(request.idCardTicket());
        } catch (RuntimeException e) {
            auditLog.idCardFailed(client, 0L, "ticket_store_failed");
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "票据存储暂不可用");
        }
        if (accountId.isEmpty()) {
            auditLog.webSessionInvalid(client);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "idCardTicket 无效、已过期或已使用");
        }
        if (utf8Length(request.name()) > AuthIdCardRequest.MAX_NAME_BYTES
                || utf8Length(request.idCard()) > AuthIdCardRequest.MAX_ID_CARD_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "姓名或证件号过长");
        }
        AuthIdCardReply reply;
        try {
            reply = idCardService.auth(new AuthIdCardRequest(accountId.get(), request.name(), request.idCard()));
        } catch (IllegalStateException e) {
            auditLog.idCardFailed(client, accountId.get(), e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "实名服务暂不可用");
        }
        if (reply.outcome() == AuthIdCardOutcome.OK
                || reply.outcome() == AuthIdCardOutcome.ALREADY_AUTHENTICATED) {
            auditLog.idCardSucceeded(client, accountId.get(), reply.adult());
        } else {
            auditLog.idCardRejected(client, accountId.get(), reply.outcome().name());
        }
        return new AuthIdCardApiRequest.Result(reply.outcome(), reply.adult());
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
}
