package com.zyd.game.loginserver.api;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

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
import com.zyd.game.loginserver.device.DeviceFingerprint;
import com.zyd.game.loginserver.device.DeviceProfileRecorder;
import com.zyd.game.loginserver.location.SessionLocation;
import com.zyd.game.loginserver.location.SessionLocationWriter;
import com.zyd.game.loginserver.ratelimit.DimensionRateLimiter;
import com.zyd.game.loginserver.ratelimit.RateLimiter;
import com.zyd.game.loginserver.session.IdCardTicketStore;
import com.zyd.game.loginserver.session.LoginTicketStore;
import com.zyd.game.loginserver.session.RedisSessionStore;
import com.zyd.game.loginserver.session.SessionRecord;
import com.zyd.game.loginserver.session.SessionStore;
import com.zyd.game.loginserver.zone.ZoneDirectory;
import com.zyd.game.loginserver.zone.ZoneRoute;
import com.zyd.game.rpc.account.AccountResolveReply;
import com.zyd.game.rpc.account.UserResolveOutcome;
import com.zyd.game.rpc.account.UserResolveReply;
import com.zyd.game.rpc.account.UserResolveRequest;
import com.zyd.game.rpc.account.UserRolesReply;
import com.zyd.game.rpc.account.UserRolesRequest;

/** 对外登录接口：渠道登录、区服列表、选服签发。 */
@RestController
@RequestMapping("/login")
public class LoginController {

    private final ChannelVerifier channelVerifier;
    private final AccountService accountService;
    private final ZoneDirectory zoneDirectory;
    private final SessionStore sessionStore;
    private final LoginTicketStore loginTickets;
    private final IdCardTicketStore idCardTickets;
    private final SessionLocationWriter locationWriter;
    private final LoginProperties properties;
    private final RateLimiter rateLimiter;
    private final AuditLog auditLog;
    private final DeviceProfileRecorder deviceRecorder;
    private final com.zyd.game.loginserver.ip.IpRiskService ipRisk;
    private final com.zyd.game.loginserver.challenge.ChallengeService challenge;
    private final com.zyd.game.loginserver.trust.TrustStateService trust;
    private final com.zyd.game.loginserver.risk.LoginDenyReader denyReader;
    private final com.zyd.game.loginserver.risk.LoginSignalPublisher signalPublisher;
    private final com.zyd.game.loginserver.risk.LoginAdmission admission;
    /** 灰度分流；{@code null} = 不分流（全部默认组，与旧行为一致）。 */
    private final com.zyd.game.loginserver.zone.CanaryRouter canary;

    /**
     * 同一登录票的选服串行。固定分段锁避免按票据建映射后的删除竞态与无限增长；
     * 不同票据哈希到同一段只会短暂互相等待，不影响授权隔离。
     */
    private final ReentrantLock[] chooseLocks = new ReentrantLock[64];

    {
        for (int i = 0; i < chooseLocks.length; i++) {
            chooseLocks[i] = new ReentrantLock();
        }
    }

    public LoginController(ChannelVerifier channelVerifier,
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, null, null);
    }

    /**
     * @param deviceRecorder 设备档案记录器；{@code null} = 不记录（单测与未配置的部署）
     * @param ipRisk         IP 号段风险；{@code null} = 不评估
     */
    public LoginController(ChannelVerifier channelVerifier,
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, deviceRecorder, ipRisk, null);
    }

    /**
     * @param deviceRecorder 设备档案记录器；{@code null} = 不记录（单测与未配置的部署）
     * @param ipRisk         IP 号段风险；{@code null} = 不评估
     * @param challenge      人机校验；{@code null} = 不校验（单测与未配置的部署）
     */
    public LoginController(ChannelVerifier channelVerifier,
                           @org.springframework.beans.factory.annotation.Qualifier("accountService")
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk,
                           com.zyd.game.loginserver.challenge.ChallengeService challenge) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, deviceRecorder, ipRisk, challenge, null);
    }

    /**
     * @param deviceRecorder 设备档案记录器；{@code null} = 不记录（单测与未配置的部署）
     * @param ipRisk         IP 号段风险；{@code null} = 不评估
     * @param challenge      人机校验；{@code null} = 不校验（单测与未配置的部署）
     * @param trust          信任分级；{@code null} = 不评估
     */
    public LoginController(ChannelVerifier channelVerifier,
                           @org.springframework.beans.factory.annotation.Qualifier("accountService")
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk,
                           com.zyd.game.loginserver.challenge.ChallengeService challenge,
                           com.zyd.game.loginserver.trust.TrustStateService trust) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, deviceRecorder, ipRisk, challenge, trust,
                null, null);
    }

    /**
     * 完整构造器（Spring 注入用）。
     *
     * @param denyReader 登录拒绝读取器；{@code null} = 不检查（单测与未配置的部署）
     * @param signalPublisher 登录服信号发布器（决策面输入）；{@code null} = 不发布
     */
    public LoginController(ChannelVerifier channelVerifier,
                           @org.springframework.beans.factory.annotation.Qualifier("accountService")
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk,
                           com.zyd.game.loginserver.challenge.ChallengeService challenge,
                           com.zyd.game.loginserver.trust.TrustStateService trust,
                           com.zyd.game.loginserver.risk.LoginDenyReader denyReader,
                           com.zyd.game.loginserver.risk.LoginSignalPublisher signalPublisher) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, deviceRecorder, ipRisk, challenge, trust,
                denyReader, signalPublisher, null);
    }

    /**
     * 完整构造器（Spring 注入用，含准入判定）。
     *
     * @param admission 登录准入（快照档位 + 拒绝镜像）；{@code null} = 只查拒绝镜像（旧行为）
     */
    @org.springframework.beans.factory.annotation.Autowired
    public LoginController(ChannelVerifier channelVerifier,
                           @org.springframework.beans.factory.annotation.Qualifier("accountService")
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk,
                           com.zyd.game.loginserver.challenge.ChallengeService challenge,
                           com.zyd.game.loginserver.trust.TrustStateService trust,
                           com.zyd.game.loginserver.risk.LoginDenyReader denyReader,
                           com.zyd.game.loginserver.risk.LoginSignalPublisher signalPublisher,
                           com.zyd.game.loginserver.risk.LoginAdmission admission) {
        this(channelVerifier, accountService, zoneDirectory, sessionStore, loginTickets, idCardTickets,
                locationWriter, properties, rateLimiter, auditLog, deviceRecorder, ipRisk, challenge, trust,
                denyReader, signalPublisher, admission, null);
    }

    /**
     * 完整构造器（含灰度分流）。
     *
     * @param canary 灰度分流；{@code null} = 不分流（全部默认组）
     */
    public LoginController(ChannelVerifier channelVerifier,
                           @org.springframework.beans.factory.annotation.Qualifier("accountService")
                           AccountService accountService,
                           ZoneDirectory zoneDirectory, SessionStore sessionStore,
                           LoginTicketStore loginTickets, IdCardTicketStore idCardTickets,
                           SessionLocationWriter locationWriter, LoginProperties properties,
                           RateLimiter rateLimiter, AuditLog auditLog, DeviceProfileRecorder deviceRecorder,
                           com.zyd.game.loginserver.ip.IpRiskService ipRisk,
                           com.zyd.game.loginserver.challenge.ChallengeService challenge,
                           com.zyd.game.loginserver.trust.TrustStateService trust,
                           com.zyd.game.loginserver.risk.LoginDenyReader denyReader,
                           com.zyd.game.loginserver.risk.LoginSignalPublisher signalPublisher,
                           com.zyd.game.loginserver.risk.LoginAdmission admission,
                           com.zyd.game.loginserver.zone.CanaryRouter canary) {
        this.channelVerifier = channelVerifier;
        this.accountService = accountService;
        this.zoneDirectory = zoneDirectory;
        this.sessionStore = sessionStore;
        this.loginTickets = loginTickets;
        this.idCardTickets = idCardTickets;
        this.locationWriter = locationWriter;
        this.properties = properties;
        this.rateLimiter = rateLimiter;
        this.auditLog = auditLog;
        this.deviceRecorder = deviceRecorder;
        this.ipRisk = ipRisk;
        this.challenge = challenge;
        this.trust = trust;
        this.denyReader = denyReader;
        this.signalPublisher = signalPublisher;
        this.admission = admission;
        this.canary = canary;
    }

    @PostMapping("/auth")
    public LoginResult login(@RequestBody(required = false) LoginRequest request,
                             jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        String deviceKey = DimensionRateLimiter.key(DimensionRateLimiter.DEVICE,
                request == null ? null : request.facilityId());
        rateLimiter.check(client, deviceKey);
        switch (rateLimiter.checkShared(deviceKey)) {
            case REJECT -> throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "请求过于频繁，请稍后再试");
            case CHALLENGE -> requireChallenge(client, "rate_limit", request == null ? null : request.deviceClass());
            case ALLOW -> {
                // 放行
            }
        }
        // IP 号段只是「提高验证等级」：数据中心/代理出口要求一次人机校验，绝不单独封禁。
        // 未启用、地址解析失败、号段表缺失时都是放行（IpRiskService 内部 fail-open）。
        com.zyd.game.risk.IpRisk ipVerdict = ipRisk == null
                ? com.zyd.game.risk.IpRisk.clean() : ipRisk.evaluate(client);
        if (ipVerdict.requiresChallenge()) {
            auditLog.ipChallenged(client, ipVerdict.kind().name(), ipVerdict.label());
            requireChallenge(client, "ip_risk", request == null ? null : request.deviceClass());
        }
        if (request == null || isBlank(request.platform()) || isBlank(request.token())) {
            throw badRequest("platform 与 token 必填");
        }
        if (utf8Length(request.platform()) > LoginRequest.MAX_PLATFORM_BYTES
                || utf8Length(request.token()) > LoginRequest.MAX_TOKEN_BYTES
                || utf8Length(request.facilityId()) > 512
                || utf8Length(request.os()) > 64
                || utf8Length(request.clientVersion()) > 64
                || utf8Length(request.deviceClass()) > 16) {
            throw badRequest("登录字段过长");
        }
        ChannelIdentity identity = channelVerifier.verify(request.platform(), request.token())
                .orElseThrow(() -> {
                    auditLog.authRejected(client, request.platform());
                    return new ResponseStatusException(HttpStatus.UNAUTHORIZED, "渠道鉴权失败");
                });
        AccountResolveReply account;
        try {
            account = accountService.resolveOrCreateAccount(
                    identity.platform(), identity.channelId(), identity.thirdAccount());
        } catch (IllegalStateException e) {
            auditLog.authFailed(client, safeReason(e));
            throw unavailable("账号服务暂不可用");
        }
        auditLog.authSucceeded(client, account.accountId());
        // 登录准入（GM 审核台下发）：拒绝镜像 + 档位快照。
        // 没装准入判定时退回只查拒绝镜像（旧行为）；读失败按「提高验证等级」处理，见 LoginAdmission。
        if (admission != null) {
            // 灰度：同一账号按分组读不同的快照；未启用灰度时组恒为 default（旧行为）。
            String group = canaryGroupOf(account.accountId(), request == null ? null : request.clientVersion());
            String snapshotGroup = canary == null ? null : canary.snapshotGroupOf(group);
            com.zyd.game.loginserver.risk.LoginAdmission.Verdict verdict =
                    admission.evaluate(client, account.accountId(), snapshotGroup);
            if (verdict.denied()) {
                auditLog.loginDenied(client, verdict.entityType() == null ? "a" : verdict.entityType(),
                        account.accountId(), verdict.untilMs());
                throw new ResponseStatusException(HttpStatus.FORBIDDEN, "LOGIN_DENIED");
            }
            if (verdict.requiresChallenge()) {
                auditLog.riskAdmission(client, account.accountId(), verdict.level().name(), verdict.reason(),
                        verdict.outcome().name());
                requireChallenge(client, "risk_" + verdict.reason(),
                        request == null ? null : request.deviceClass());
            }
        } else {
            requireNotDenied(client, account.accountId());
        }
        // 设备档案是旁路数据：失败不影响登录（DeviceProfileRecorder 内部 fail-open）。
        DeviceProfileRecorder.Outcome deviceOutcome = deviceRecorder == null
                ? new DeviceProfileRecorder.Outcome(false, false, 0)
                : deviceRecorder.record(
                        DeviceFingerprint.of(request.facilityId(), request.os(), request.clientVersion()),
                        account.accountId());
        if (deviceOutcome.recorded()) {
            auditLog.deviceProfiled(client, account.accountId(), deviceOutcome.newPair(),
                    deviceOutcome.accountCount());
        }
        // 信任分级（旁路）：只影响返回给客户端的档位，绝不影响登录成败。
        String trustTier = null;
        if (trust != null && properties.trust().enabled()) {
            com.zyd.game.risk.TrustTier tier = trust.record(account.accountId(), account.hadAuth(),
                    deviceOutcome.accountCount());
            if (tier != null) {
                trustTier = tier.name();
                auditLog.trustEvaluated(client, account.accountId(), tier.name(), deviceOutcome.accountCount());
            }
        }
        // 信号发布（旁路，来源 ls）：给决策面提供登录侧证据；失败不影响登录。
        if (signalPublisher != null) {
            signalPublisher.publish(account.accountId(), client, deviceOutcome.accountCount(),
                    trustTier, System.currentTimeMillis());
        }
        try {
            return new LoginResult(account.accountId(), loginTickets.issue(account.accountId()),
                    idCardTickets.issue(account.accountId()), account.created(), account.hadAuth(), account.adult(),
                    trustTier);
        } catch (RuntimeException e) {
            auditLog.authFailed(client, "ticket_store_failed");
            throw unavailable("票据存储暂不可用");
        }
    }

    @PostMapping("/zones")
    public ZoneDirectoryView zones(@RequestBody(required = false) ZoneListRequest request,
                                   jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        final long accountId;
        try {
            accountId = requireAccount(request == null ? null : request.loginTicket(), client, "zones");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ticketStoreUnavailable(client, "zones");
        }
        if (request != null && request.packageId() != null && request.packageId().length() > 100) {
            throw badRequest("packageId 过长");
        }
        final List<com.zyd.game.loginserver.LoginProperties.Zone> zones;
        try {
            zones = zoneDirectory.all();
        } catch (RuntimeException e) {
            auditLog.zoneListFailed(client, "zone_directory_unavailable");
            throw unavailable("区服目录暂不可用");
        }
        // 灰度：只展示对该组可见的区服（无 canary 标签的区服对所有组可见，未启用灰度时全部可见）。
        final String canaryGroup = canaryGroupOf(accountId, request == null ? null : request.clientVersion());
        final List<com.zyd.game.loginserver.LoginProperties.Zone> visibleZones = canary == null
                ? zones
                : zones.stream().filter(zone -> canary.visible(zone, canaryGroup)).toList();
        ZoneDirectoryView.LastLogin lastLogin = null;
        String lastLoginStatus = ZoneDirectoryView.LAST_LOGIN_NONE;
        try {
            com.zyd.game.rpc.account.UserRolesReply roles = accountService.listRoles(
                    new UserRolesRequest(accountId));
            lastLogin = ZoneDirectoryView.selectLastLogin(roles.roles());
            if (lastLogin != null) {
                lastLoginStatus = ZoneDirectoryView.LAST_LOGIN_AVAILABLE;
            }
        } catch (RuntimeException e) {
            // 上次登录只是目录的辅助标记：角色服务故障不能把“选哪个服”也变成不可用。
            lastLoginStatus = ZoneDirectoryView.LAST_LOGIN_UNAVAILABLE;
            auditLog.zoneLastLoginFailed(client, accountId, safeReason(e));
        }
        return ZoneDirectoryView.from(visibleZones, lastLogin, lastLoginStatus, zoneId -> {
            try {
                return zoneDirectory.route(zoneId)
                        .map(com.zyd.game.loginserver.zone.ZoneRoute::zoneUnitId).orElse(0);
            } catch (RuntimeException e) {
                return 0;
            }
        }, canaryGroup);
    }

    @PostMapping("/roles")
    public UserRolesReply roles(@RequestBody(required = false) RoleListRequest request,
                                jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        long accountId;
        try {
            accountId = requireAccount(request == null ? null : request.loginTicket(), client, "roles");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            auditLog.rolesFailed(client, 0L, "ticket_store_failed");
            throw unavailable("票据存储暂不可用");
        }
        int zoneId = request == null || request.zoneId() == null ? 0 : request.zoneId();
        if (zoneId < 0) {
            throw badRequest("zoneId 不能为负");
        }
        String roleName = request == null ? null : request.roleName();
        if (roleName != null && utf8Length(roleName) > UserRolesRequest.MAX_ROLE_NAME_BYTES) {
            throw badRequest("roleName 过长");
        }
        try {
            UserRolesRequest rolesRequest = new UserRolesRequest(accountId, roleName, zoneId).normalized();
            UserRolesReply reply = accountService.listRoles(rolesRequest);
            auditLog.rolesSucceeded(client, accountId, reply.roles().size());
            return reply;
        } catch (IllegalStateException e) {
            auditLog.rolesFailed(client, accountId, safeReason(e));
            throw unavailable("角色服务暂不可用");
        }
    }

    @PostMapping("/choose")
    public ChooseZoneResult choose(@RequestBody(required = false) ChooseZoneRequest request,
                                    jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        rateLimiter.check(client);
        long accountId;
        try {
            accountId = requireAccount(request == null ? null : request.loginTicket(), client, "choose");
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            throw ticketStoreUnavailable(client, "choose");
        }
        if (request == null) {
            throw badRequest("请求体必填");
        }
        if (request.zoneId() <= 0) {
            throw badRequest("zoneId 必填");
        }
        validateDeviceFields(request);

        ReentrantLock lock = lockFor(request.loginTicket());
        lock.lock();
        try {
            // 等锁期间票据可能已过期/被重新登录轮换，必须重新读取。
            try {
                accountId = requireAccount(request.loginTicket(), client, "choose");
            } catch (ResponseStatusException e) {
                throw e;
            } catch (RuntimeException e) {
                throw ticketStoreUnavailable(client, "choose");
            }
            ZoneRoute route;
            try {
                // 目录未登记的区号仍交给默认 owner：它可能持有额外的合服重定向信息。
                route = zoneDirectory.route(request.zoneId())
                        .orElse(ZoneRoute.defaultPeer(request.zoneId(), 0));
            } catch (RuntimeException e) {
                auditLog.chooseFailed(client, accountId, request.zoneId(), "zone_route_unavailable");
                throw unavailable("区服路由暂不可用");
            }
            if (route.peerMissing()) {
                auditLog.chooseRejected(client, accountId, request.zoneId(), "ZONE_PEER_UNAVAILABLE");
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "ZONE_PEER_UNAVAILABLE");
            }
            // 灰度：列表里已按组隐藏的区服，直接选也必须拒绝（否则绕过 /zones 的筛选）。
            if (canary != null) {
                String group = canaryGroupOf(accountId, request.clientVersion());
                java.util.Optional<LoginProperties.Zone> target;
                try {
                    target = zoneDirectory.find(request.zoneId());
                } catch (RuntimeException e) {
                    auditLog.chooseFailed(client, accountId, request.zoneId(), "zone_route_unavailable");
                    throw unavailable("区服路由暂不可用");
                }
                if (target.isPresent() && !canary.visible(target.get(), group)) {
                    auditLog.chooseRejected(client, accountId, request.zoneId(), "ZONE_CANARY_HIDDEN");
                    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "ZONE_CANARY_HIDDEN");
                }
            }
            UserResolveReply resolved;
            try {
                resolved = accountService.resolveOrCreateUser(new UserResolveRequest(accountId,
                        request.zoneId(), nullToEmpty(request.deviceInfo()), nullToEmpty(request.os()),
                        nullToEmpty(request.clientVersion())), route.peer());
            } catch (IllegalStateException e) {
                auditLog.chooseFailed(client, accountId, request.zoneId(), safeReason(e));
                throw unavailable("角色服务暂不可用");
            }
            if (resolved.outcome() != UserResolveOutcome.OK) {
                auditLog.chooseRejected(client, accountId, request.zoneId(), resolved.outcome().name());
                throw zoneConflict(resolved.outcome());
            }

            String sessionId;
            try {
                sessionId = sessionStore.issue(new SessionRecord(resolved.userId(), accountId,
                        client, resolved.zoneId(), 0L));
                locationWriter.write(resolved.userId(), new SessionLocation(resolved.zoneUnitId(),
                        resolved.zoneId(), resolved.hostPort()));
            } catch (RedisSessionStore.ConcurrentSessionRotationException e) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "登录状态正在轮换，请使用同一票据重试");
            } catch (RuntimeException e) {
                auditLog.chooseFailed(client, accountId, request.zoneId(), "session_store_failed");
                throw unavailable("会话存储暂不可用");
            }
            auditLog.chooseSucceeded(client, accountId, resolved.userId(), resolved.zoneId());
            return new ChooseZoneResult(sessionId, resolved.userId(), accountId, resolved.zoneId(),
                    resolved.zoneUnitId(), resolved.hostPort(), resolved.created());
        } finally {
            lock.unlock();
        }
    }

    /**
     * 账号或来源 IP 被 GM 拒绝时抛 403。
     *
     * <p>为什么不拒绝整个登录：拒绝是运营处置（作弊/刷号/风控），
     * 403 让客户端能明确提示「账号受限」，而不是混在 401 里让人以为是口令错。
     */
    private void requireNotDenied(String client, long accountId) {
        if (denyReader == null) {
            return;
        }
        long accountUntil = denyReader.deniedUntilMs("a", Long.toString(accountId));
        if (accountUntil > 0L) {
            auditLog.loginDenied(client, "account", accountId, accountUntil);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "LOGIN_DENIED");
        }
        long ipUntil = denyReader.deniedUntilMs("i", client);
        if (ipUntil > 0L) {
            auditLog.loginDenied(client, "ip", accountId, ipUntil);
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "LOGIN_DENIED");
        }
    }

    /**
     * 要求人机校验：未启用校验器时退回纯 429（与之前的行为一致）。
     *
     * @param deviceClass 机型档位提示（可空；只用于抬升难度，不可信）
     */
    private void requireChallenge(String client, String source, String deviceClass) {
        if (challenge == null || !properties.challenge().enabled()) {
            throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "CHALLENGE_REQUIRED");
        }
        if (challenge.passed(client)) {
            return;
        }
        java.util.Optional<com.zyd.game.loginserver.challenge.ChallengeService.Challenge> issued =
                challenge.issue(client, deviceClass);
        if (issued.isEmpty()) {
            // 存储不可用：不能整体挡住登录，退回放行（与限流的 fail-open 一致）。
            return;
        }
        auditLog.challengeIssued(client, source, issued.get().difficultyBits());
        throw new com.zyd.game.loginserver.challenge.ChallengeRequiredException(issued.get());
    }

    /**
     * 兑换人机校验：客户端解出 nonce 后调用，成功返回 {@code {"passed": true}}，
     * 随后重发原登录请求即可。
     */
    @PostMapping("/challenge")
    public java.util.Map<String, Boolean> challenge(@RequestBody(required = false) ChallengeRequest request,
                                                   jakarta.servlet.http.HttpServletRequest http) {
        String client = ClientAddress.resolve(http, properties.rateLimit().trustForwardedFor());
        if (challenge == null || !properties.challenge().enabled()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未启用");
        }
        boolean passed = request != null
                && challenge.verify(request.token(), request.nonce(), client);
        auditLog.challengeResult(client, passed);
        if (!passed) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CHALLENGE_FAILED");
        }
        return java.util.Map.of("passed", true);
    }

    private long requireAccount(String ticket, String client, String action) {
        Optional<Long> accountId = loginTickets.find(ticket);
        if (accountId.isEmpty()) {
            auditLog.ticketInvalid(client, "login", action);
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "loginTicket 无效或已过期");
        }
        return accountId.get();
    }

    private ReentrantLock lockFor(String ticket) {
        return chooseLocks[Math.floorMod(ticket.hashCode(), chooseLocks.length)];
    }

    /** 灰度分组；未装配分流器时恒为默认组。 */
    private String canaryGroupOf(long accountId, String clientVersion) {
        return canary == null
                ? com.zyd.game.loginserver.zone.CanaryRouter.DEFAULT_GROUP
                : canary.groupOf(accountId, clientVersion);
    }

    private static void validateDeviceFields(ChooseZoneRequest request) {
        if (utf8Length(request.deviceInfo()) > UserResolveRequest.MAX_DEVICE_BYTES
                || utf8Length(request.os()) > UserResolveRequest.MAX_OS_BYTES
                || utf8Length(request.clientVersion()) > UserResolveRequest.MAX_CLIENT_VERSION_BYTES) {
            throw badRequest("设备或版本字段过长");
        }
    }

    private static int utf8Length(String value) {
        return value == null ? 0 : value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    private static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }

    private static ResponseStatusException zoneConflict(UserResolveOutcome outcome) {
        String reason = switch (outcome) {
            case ZONE_NOT_FOUND -> "ZONE_NOT_FOUND";
            case ZONE_CLOSED -> "ZONE_CLOSED";
            case ZONE_FULL -> "ZONE_FULL";
            case ZONE_MIGRATING -> "ZONE_MIGRATING";
            case ZONE_DISABLED -> "ZONE_DISABLED";
            case OK -> throw new IllegalArgumentException("OK 不是拒绝");
        };
        return new ResponseStatusException(HttpStatus.CONFLICT, reason);
    }

    private ResponseStatusException ticketStoreUnavailable(String client, String action) {
        if ("zones".equals(action)) {
            auditLog.zoneListFailed(client, "ticket_store_failed");
        } else {
            auditLog.chooseFailed(client, 0L, 0, "ticket_store_failed");
        }
        return unavailable("票据存储暂不可用");
    }

    /** 只保留异常类型，避免把 SQL、地址或内部 message 回显/写入普通审计。 */
    private static String safeReason(Throwable error) {
        return error == null ? "unknown" : error.getClass().getSimpleName();
    }
}
