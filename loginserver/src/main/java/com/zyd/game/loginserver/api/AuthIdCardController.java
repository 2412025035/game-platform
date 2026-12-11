package com.zyd.game.loginserver.api;

import java.util.Optional;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.IdCardService;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.WebSessionStore;
import com.zyd.game.rpc.account.AuthIdCardOutcome;
import com.zyd.game.rpc.account.AuthIdCardReply;
import com.zyd.game.rpc.account.AuthIdCardRequest;

/**
 * 实名接口：{@code POST /login/authIdCard}。
 *
 * <p><b>凭证</b>：必须带 {@code webSessionId}（登录接口签发，5 分钟有效，一次性）。
 * 缺失 / 过期 → 401；已用掉也视为过期（{@link WebSessionStore#consume}）。
 *
 * <p><b>结果码映射</b>：业务失败（姓名/身份证格式、不一致等）回 200 + 结果码，
 * 由客户端展示对应提示；对端不可用回 503。这样与游戏服「业务失败是正常应答」的口径一致。
 *
 * <p><b>不打印敏感数据</b>：姓名、身份证、webSessionId 都不进日志；审计只记 accountId
 * 与结果码（见 {@link AuditLog} 与 {@code Redaction}）。
 */
@RestController
@RequestMapping("/login")
public class AuthIdCardController {

    private final WebSessionStore webSessionStore;
    private final IdCardService idCardService;
    private final RateLimiter rateLimiter;
    private final AuditLog auditLog;
    private final LoginProperties properties;

    public AuthIdCardController(WebSessionStore webSessionStore, IdCardService idCardService,
                                RateLimiter rateLimiter, AuditLog auditLog, LoginProperties properties) {
        this.webSessionStore = webSessionStore;
        this.idCardService = idCardService;
        this.rateLimiter = rateLimiter;
        this.auditLog = auditLog;
        this.properties = properties;
    }

    @PostMapping("/authIdCard")
    public AuthIdCardApiRequest.Result authIdCard(@RequestBody AuthIdCardApiRequest request,
                                                  jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请求体必填");
        }
        // 一次性凭证：无论后续成败都消耗掉，避免同一个凭证重放。
        Optional<Long> accountId = webSessionStore.consume(request.webSessionId());
        if (accountId.isEmpty()) {
            auditLog.webSessionInvalid(client);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "webSessionId 无效或已过期");
        }
        AuthIdCardReply reply;
        try {
            reply = idCardService.auth(new AuthIdCardRequest(accountId.get(), request.name(), request.idCard()));
        } catch (IllegalStateException e) {
            auditLog.idCardFailed(client, accountId.get(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
        if (reply.outcome() == AuthIdCardOutcome.OK) {
            auditLog.idCardSucceeded(client, accountId.get(), reply.adult());
        } else {
            auditLog.idCardRejected(client, accountId.get(), reply.outcome().name());
        }
        return new AuthIdCardApiRequest.Result(reply.outcome(), reply.adult());
    }
}
