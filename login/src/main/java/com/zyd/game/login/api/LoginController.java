package com.zyd.game.login.api;

import java.util.List;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.login.LoginProperties;
import com.zyd.game.login.account.AccountService;
import com.zyd.game.login.channel.ChannelIdentity;
import com.zyd.game.login.channel.ChannelVerifier;
import com.zyd.game.login.session.SessionRecord;
import com.zyd.game.login.session.SessionStore;
import com.zyd.game.login.session.WebSessionStore;
import com.zyd.game.login.location.SessionLocation;
import com.zyd.game.login.location.SessionLocationWriter;
import com.zyd.game.login.zone.ZoneDirectory;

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

    public LoginController(ChannelVerifier channelVerifier, AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           WebSessionStore webSessionStore, SessionLocationWriter locationWriter,
                           LoginProperties properties) {
        this.channelVerifier = channelVerifier;
        this.accountService = accountService;
        this.zoneDirectory = zoneDirectory;
        this.sessionStore = sessionStore;
        this.webSessionStore = webSessionStore;
        this.locationWriter = locationWriter;
        this.properties = properties;
    }

    /** 渠道鉴权 → accountId + 短时凭证。 */
    @PostMapping("/auth")
    public LoginResult login(@RequestBody LoginRequest request) {
        if (request == null || isBlank(request.platform()) || isBlank(request.token())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "platform 与 token 必填");
        }
        ChannelIdentity identity = channelVerifier.verify(request.platform(), request.token())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.UNAUTHORIZED, "渠道鉴权失败"));
        long accountId = callAccount(() -> accountService.resolveOrCreateAccount(
                identity.platform(), identity.channelId(), identity.thirdAccount()));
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
    public ChooseZoneResult choose(@RequestBody ChooseZoneRequest request) {
        if (request == null || request.accountId() <= 0) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "accountId 必填");
        }
        LoginProperties.Zone zone = zoneDirectory.findOpen(request.zoneId())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.CONFLICT,
                        "区服不存在或未开放：" + request.zoneId()));

        long userId = callAccount(() -> accountService.resolveOrCreateUser(request.accountId(), zone.zoneId()));
        String sessionId = sessionStore.issue(new SessionRecord(userId, request.accountId(),
                clientIp(), zone.zoneId(), 0L));
        locationWriter.write(userId, new SessionLocation(zone.zoneUnitId(), zone.zoneId(), zone.hostPort()));
        return new ChooseZoneResult(sessionId, userId, zone.zoneId(), false);
    }

    /** 账号契约的失败统一折成 503：这是部署/对端问题，不是玩家输入问题。 */
    private static long callAccount(java.util.function.LongSupplier call) {
        try {
            return call.getAsLong();
        } catch (IllegalStateException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, e.getMessage(), e);
        }
    }

    /**
     * 客户端 IP。
     *
     * <p>当前先返回 {@code unknown}：真实 IP 要取 {@code X-Forwarded-For}（且只在受信代理后信任），
     * 属于部署形态相关的配置，P2 收尾时随限流一起做。
     */
    private static String clientIp() {
        return "unknown";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
