package com.zyd.game.loginserver.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.loginserver.LoginProperties;
import com.zyd.game.loginserver.account.AccountService;
import com.zyd.game.loginserver.audit.AuditLog;
import com.zyd.game.loginserver.channel.ChannelIdentity;
import com.zyd.game.loginserver.channel.ChannelVerifier;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.SessionRecord;
import com.zyd.game.loginserver.session.SessionStore;
import com.zyd.game.loginserver.session.WebSessionStore;
import com.zyd.game.loginserver.location.SessionLocation;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.zone.ZoneDirectory;

/**
 * 对外登录接口（最小集）：登录、区服列表、选服签发。
 *
 * <p><b>状态码口径</b>：渠道鉴权失败 401；区服不存在 / 未开放 409（客户端能重选）；
 * 入参不合法 400；账号契约未配置 503（部署问题，不是玩家的问题）。
 *
 * <p><b>不打印敏感数据</b>：渠道 token、会话 token、身份证一律不进日志。
 */
@RestController
@RequestMapping("/login")
public class LoginController {

    private final ChannelVerifier channelVerifier;
    private final AccountService accountService;
    private final ZoneDirectory zoneDirectory;
    private final SessionStore sessionStore;
    private final WebSessionStore webSessionStore;
    private final SessionLocationWriter locationWriter;
    private final LoginProperties properties;
    private final RateLimiter rateLimiter;
    private final AuditLog auditLog;

    public LoginController(ChannelVerifier channelVerifier, AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           WebSessionStore webSessionStore, SessionLocationWriter locationWriter,
                           LoginProperties properties, RateLimiter rateLimiter, AuditLog auditLog) {
        this.channelVerifier = channelVerifier;
        this.accountService = accountService;
        this.zoneDirectory = zoneDirectory;
        this.sessionStore = sessionStore;
        this.webSessionStore = webSessionStore;
        this.locationWriter = locationWriter;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.auditLog = auditLog;
    }

    /** 渠道鉴权 → accountId + 短时凭证。 */
    @PostMapping("/auth")
    public LoginResult login(@RequestBody LoginRequest request, jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        if (request == null || isBlank(request.platform()) || isBlank(request.token())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "platform 与 token 必填");
        }
        ChannelIdentity identity = channelVerifier.verify(request.platform(), request.token())
                .orElseThrow(() -> {
                    auditLog.authRejected(client, request.platform());
                    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "渠道鉴权失败");
                });
        long accountId;
        try {
            accountId = accountService.resolveOrCreateAccount(
                    identity.platform(), identity.channelId(), identity.thirdAccount());
        } catch (IllegalStateException e) {
            auditLog.authFailed(client, e.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
        auditLog.authSucceeded(client, accountId);
        return new LoginResult(accountId, webSessionStore.issue(accountId));
    }

    /** 区服列表（只读目录；不返回任何凭据）。 */
    @PostMapping("/zones")
    public List<LoginProperties.Zone> zones() {
        return zoneDirectory.all();
    }

    /**
     * 选服并签发会话。
     *
     * <p>顺序：校验可登录 → 解析或创建用户 → 签发 token → 写位置。
     * 位置写入失败会让整个请求失败（不能回「登录成功但位置未知」）。
     */
    @PostMapping("/choose")
    public ChooseZoneResult choose(@RequestBody ChooseZoneRequest request,
                                   jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        if (request == null || request.accountId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "accountId 必填");
        }
        LoginProperties.Zone zone = zoneDirectory.findOpen(request.zoneId())
                .orElseThrow(() -> {
                    auditLog.chooseRejected(client, request.accountId(), request.zoneId(), "zone_unavailable");
                    return new ResponseStatusException(HttpStatus.CONFLICT,
                            "区服不存在或未开放：" + request.zoneId());
                });

        long userId;
        try {
            userId = accountService.resolveOrCreateUser(request.accountId(), zone.zoneId());
        } catch (IllegalStateException e) {
            auditLog.chooseFailed(client, request.accountId(), request.zoneId(), e.getMessage());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
        String sessionId = sessionStore.issue(new SessionRecord(userId, request.accountId(),
                client, zone.zoneId(), 0L));
        locationWriter.write(userId, new SessionLocation(zone.zoneUnitId(), zone.zoneId(), zone.hostPort()));
        auditLog.chooseSucceeded(client, request.accountId(), userId, zone.zoneId());
        return new ChooseZoneResult(sessionId, userId, zone.zoneId(), false);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
