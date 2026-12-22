package com.zyd.game.gm.risk;

import java.util.List;
import java.util.Map;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 风控审核台的接口。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>GET</td><td>{@code /api/gm/risk/overview}</td><td>{@code GM_VIEWER}</td><td>待审数 + 最近处置</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/risk/reviews}</td><td>{@code GM_VIEWER}</td><td>审核队列</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/reviews/{id}/decide}</td><td>{@code GM_OPERATOR}</td><td>处理线索</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/actions}</td><td>{@code GM_OPERATOR}</td><td>执行处置</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/risk/entities/{type}/{id}/history}</td><td>{@code GM_VIEWER}</td><td>处置历史</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/risk/whitelist}</td><td>{@code GM_VIEWER}</td><td>列白名单</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/whitelist}</td><td>{@code GM_OPERATOR}</td><td>加白名单</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/whitelist/{id}/revoke}</td><td>{@code GM_OPERATOR}</td><td>撤销白名单</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/risk/denies}</td><td>{@code GM_VIEWER}</td><td>列登录拒绝</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/denies}</td><td>{@code GM_OPERATOR}</td><td>拒绝登录 / 连接</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/risk/denies/allow}</td><td>{@code GM_OPERATOR}</td><td>解除拒绝</td></tr>
 * </table>
 *
 * <p><b>身份来自会话</b>：操作员取自 {@link Authentication}，请求体里的身份一律不信。
 *
 * <p><b>默认关闭</b>：{@code gm.risk.enabled=false} 时整个控制器不存在（404）。
 */
@RestController
@RequestMapping("/api/gm/risk")
@ConditionalOnProperty(name = "gm.risk.enabled", havingValue = "true")
public class GmRiskController {

    private final GmRiskService service;

    private final RecentEntityIndex recentEntityIndex;

    public GmRiskController(GmRiskService service, RecentEntityIndex recentEntityIndex) {
        this.service = service;
        this.recentEntityIndex = recentEntityIndex;
    }

    /** 概览：待审条数与最近的处置。 */
    @GetMapping("/overview")
    public GmRiskService.Overview overview(@RequestParam(name = "recentLimit", defaultValue = "20") int recentLimit) {
        return service.overview(recentLimit);
    }

    /** 看板统计：窗口内入队 / 处理 / 处置，以及当前生效的拒绝与白名单（默认 24 小时）。 */
    @GetMapping("/stats")
    public GmRiskService.Stats stats(@RequestParam(name = "windowHours", defaultValue = "24") int windowHours) {
        return service.stats(windowHours);
    }

    /** 看板按组汇总（拒绝数 / 误伤申诉数 / 线索数）。 */
    @GetMapping("/stats/groups")
    public GmRiskService.GroupStats groupStats(
            @RequestParam(name = "windowHours", defaultValue = "24") int windowHours) {
        return service.stats(windowHours).groups();
    }

    /**
     * 手工登记一条线索（决策面落地前，工单 / 举报 / 截图得到的线索走这里）。
     *
     * <p>写动作进 {@code risk_action}（REVIEW），操作员来自会话。
     */
    @PostMapping("/reviews")
    public RiskReview enqueue(@RequestBody(required = false) EnqueueRequest request,
                              Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（entityType / entityId / level / reason 必填）");
        }
        return service.enqueueReview(operator, request.entityType(), request.entityId(), request.level(),
                request.reason(), request.signals());
    }

    /** 审核队列（默认只看待处理）。 */
    @GetMapping("/reviews")
    public List<RiskReview> reviews(
            @RequestParam(name = "status", required = false) RiskReview.Status status,
            @RequestParam(name = "entityType", required = false) EntityType entityType,
            @RequestParam(name = "entityId", required = false) String entityId,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return service.reviews(status, entityType, entityId, limit);
    }

    /** 处理一条线索。 */
    @PostMapping("/reviews/{reviewId}/decide")
    public RiskReview decide(@PathVariable("reviewId") long reviewId,
                             @RequestBody(required = false) DecideRequest request,
                             Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（status 必填）");
        }
        return service.decideReview(operator, reviewId, request.status(), request.comment());
    }

    /** 对一个实体执行处置（观察 / 限速 / 限制 / 挑战 / 封禁 / 解封 …）。 */
    @PostMapping("/actions")
    public RiskActionRecord act(@RequestBody(required = false) ActionRequest request,
                                Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（action / entityType / entityId / reason 必填）");
        }
        return service.act(operator, request.action(), request.entityType(), request.entityId(),
                request.reason(), request.evidence(), request.expireHours(),
                RiskGroup.of(request.group()));
    }

    /** 一个实体的处置历史。 */
    @GetMapping("/entities/{entityType}/{entityId}/history")
    public List<RiskActionRecord> history(@PathVariable("entityType") String entityType,
                                          @PathVariable("entityId") String entityId,
                                          @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return service.history(EntityType.fromCode(entityType), entityId, limit);
    }

    /**
     * 批量处置：一次对多个实体执行同一动作。
     *
     * <p>先整体校验（集合非空、不超过上限、id 与时限合法），任何一项不合法则一条都不执行；
     * 执行阶段逐条独立，失败在 {@code failures} 里如实返回。
     */
    @PostMapping("/actions/batch")
    public GmRiskService.BatchResult actBatch(@RequestBody(required = false) BatchActionRequest request,
                                              Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException(
                    "缺少请求体（action / entityType / entityIds / reason 必填）");
        }
        return service.actBatch(operator, request.action(), request.entityType(), request.entityIds(),
                request.reason(), request.expireHours());
    }

    /** 列白名单（含过期与已撤销）。 */
    @GetMapping("/whitelist")
    public List<RiskWhitelistEntry> whitelist(@RequestParam(name = "limit", defaultValue = "100") int limit) {
        return service.whitelist(limit);
    }

    /** 加白名单（必须给有效期）。 */
    @PostMapping("/whitelist")
    public RiskWhitelistEntry addWhitelist(@RequestBody(required = false) WhitelistRequest request,
                                           Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（entityType / entityId / reason / expireHours 必填）");
        }
        return service.addWhitelist(operator, request.entityType(), request.entityId(), request.reason(),
                request.expireHours());
    }

    /** 撤销白名单。 */
    @PostMapping("/whitelist/{whitelistId}/revoke")
    public RiskWhitelistEntry revokeWhitelist(@PathVariable("whitelistId") long whitelistId,
                                              @RequestBody(required = false) ReasonRequest request,
                                              Authentication authentication) {
        String operator = requireOperator(authentication);
        return service.revokeWhitelist(operator, whitelistId, request == null ? null : request.reason());
    }

    /** 列登录拒绝（含过期与已解除）。 */
    @GetMapping("/denies")
    public List<RiskLoginDeny> denies(@RequestParam(name = "limit", defaultValue = "100") int limit) {
        return service.denies(limit);
    }

    /** 登记一条申诉（客服 / GM 代录；玩家原文只进申诉表）。 */
    @PostMapping("/appeals")
    public RiskAppeal fileAppeal(@RequestBody(required = false) AppealRequest request,
                                 Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（entityType / entityId / content 必填）");
        }
        return service.fileAppeal(operator, request.entityType(), request.entityId(), request.userId(),
                request.content(), RiskGroup.of(request.group()));
    }

    /** 申诉队列（默认看全部，可按状态过滤）。 */
    @GetMapping("/appeals")
    public List<RiskAppeal> appeals(
            @RequestParam(name = "status", required = false) RiskAppeal.Status status,
            @RequestParam(name = "entityType", required = false) EntityType entityType,
            @RequestParam(name = "entityId", required = false) String entityId,
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return service.appeals(status, entityType, entityId, limit);
    }

    /** 处理一条申诉：接受会解除生效中的登录拒绝，驳回只留证据。 */
    @PostMapping("/appeals/{appealId}/decide")
    public RiskAppeal decideAppeal(@PathVariable("appealId") long appealId,
                                   @RequestBody(required = false) AppealDecideRequest request,
                                   Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（status / handleResult 必填）");
        }
        return service.decideAppeal(operator, appealId, request.status(), request.handleResult());
    }

    /** 拒绝登录 / 连接（必须给截止小时数）。 */
    @PostMapping("/denies")
    public RiskLoginDeny deny(@RequestBody(required = false) DenyRequest request,
                              Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（entityType / entityId / reason / untilHours 必填）");
        }
        return service.denyLogin(operator, request.entityType(), request.entityId(), request.reason(),
                request.untilHours());
    }

    /** 解除该实体全部生效中的登录拒绝。 */
    @PostMapping("/denies/allow")
    public Map<String, Object> allow(@RequestBody(required = false) AllowRequest request,
                                     Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（entityType / entityId 必填）");
        }
        int revoked = service.allowLogin(operator, request.entityType(), request.entityId(),
                request.reason());
        return Map.of("revoked", revoked);
    }

    /**
     * 登记一批「最近有信号」的实体，供决策面下一轮从共享存储读回。
     *
     * <p>这是运行时的提示入口（游戏服 / 登录服的信号发布方或运维脚本调用），
     * 不是人工审核接口：它不写任何处置，只影响决策面「下一轮看谁」。
     *
     * @param entities 实体（类型短码 + id）
     * @return 登记后的索引规模
     */
    @PostMapping("/entities/hint")
    public Map<String, Object> hintEntities(@RequestBody(required = false) List<EntityHint> entities) {
        if (entities == null || entities.isEmpty()) {
            return Map.of("indexed", recentEntityIndex.size());
        }
        for (EntityHint hint : entities) {
            if (hint == null || hint.type() == null || hint.id() == null) {
                continue;
            }
            // 形态校验交给 EntityType：未知类型不登记（读回来也不会认识）。
            EntityType.fromCode(hint.type());
            recentEntityIndex.touch(hint.type(), hint.id());
        }
        return Map.of("indexed", recentEntityIndex.size());
    }

    /** 一个实体提示。 */
    public record EntityHint(String type, String id) {
    }

    /** 参数非法 → 400。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /** 业务冲突（已被别人处理 / 不存在）→ 409。 */
    @ExceptionHandler(GmRiskConflictException.class)
    public ResponseEntity<Map<String, String>> conflict(GmRiskConflictException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("reason", e.reason(), "message", String.valueOf(e.getMessage())));
    }

    /** 依赖不可用（镜像 Redis 未配置 / 刷新失败）→ 503。 */
    @ExceptionHandler(GmRiskUnavailableException.class)
    public ResponseEntity<Map<String, String>> unavailable(GmRiskUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("reason", e.reason(), "message", String.valueOf(e.getMessage())));
    }

    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "必须由已认证的操作员发起（操作员进证据，不接受请求体里的身份）");
        }
        return authentication.getName();
    }

    /**
     * 处理线索的请求体。
     *
     * @param status  终态（APPROVED / BANNED / DISMISSED）
     * @param comment 处理意见（可空）
     */
    public record DecideRequest(RiskReview.Status status, String comment) {
    }

    /**
     * 手工登记线索的请求体。
     *
     * @param entityType 实体类型
     * @param entityId   实体 id
     * @param level      档位 L0..L6
     * @param reason     原因
     * @param signals    证据摘要（可空）
     */
    public record EnqueueRequest(EntityType entityType, String entityId, String level, String reason,
                                 String signals) {
    }

    /**
     * 处置请求体。
     *
     * @param action      动作
     * @param entityType  实体类型
     * @param entityId    实体 id
     * @param reason      原因
     * @param evidence    依据（可空）
     * @param expireHours 到期小时数（改变玩家体验的动作必填）
     * @param group       灰度/规则分组（看板按组统计用；可空 = default）
     */
    public record ActionRequest(RiskActionType action, EntityType entityType, String entityId,
                                String reason, String evidence, Long expireHours, String group) {

        /** 兼容旧调用点：未指定分组归默认组。 */
        public ActionRequest(RiskActionType action, EntityType entityType, String entityId,
                             String reason, String evidence, Long expireHours) {
            this(action, entityType, entityId, reason, evidence, expireHours, null);
        }
    }

    /**
     * 批量处置请求体。
     *
     * @param action      动作
     * @param entityType  实体类型（整批同一类型）
     * @param entityIds   实体 id 集合（非空、去重、最多 {@code MAX_BATCH} 个）
     * @param reason      原因
     * @param expireHours 到期小时数（规则同单条）
     */
    public record BatchActionRequest(RiskActionType action, EntityType entityType,
                                     List<String> entityIds, String reason, Long expireHours) {
    }

    /**
     * 加白名单请求体。
     *
     * @param entityType  目标类型
     * @param entityId    目标值
     * @param reason      原因
     * @param expireHours 有效期小时数（必填）
     */
    public record WhitelistRequest(EntityType entityType, String entityId, String reason,
                                   long expireHours) {
    }

    /**
     * 拒绝登录请求体。
     *
     * @param entityType 实体类型
     * @param entityId   实体 id
     * @param reason     原因
     * @param untilHours 拒绝小时数（必填）
     */
    public record DenyRequest(EntityType entityType, String entityId, String reason, long untilHours) {
    }

    /**
     * 解除拒绝请求体。
     *
     * @param entityType 实体类型
     * @param entityId   实体 id
     * @param reason     原因（可空）
     */
    public record AllowRequest(EntityType entityType, String entityId, String reason) {
    }

    /**
     * 只带原因的请求体（撤销白名单）。
     *
     * @param reason 原因（可空）
     */
    public record ReasonRequest(String reason) {
    }

    /**
     * 登记申诉的请求体。
     *
     * @param entityType 申诉对象类型
     * @param entityId   申诉对象 id
     * @param userId     提交申诉的玩家（可空）
     * @param content    玩家原文
     * @param group      灰度/规则分组（误伤申诉按组统计用；可空 = default）
     */
    public record AppealRequest(EntityType entityType, String entityId, Long userId,
                                String content, String group) {

        /** 兼容旧调用点：未指定分组归默认组。 */
        public AppealRequest(EntityType entityType, String entityId, Long userId, String content) {
            this(entityType, entityId, userId, content, null);
        }
    }

    /**
     * 处理申诉的请求体。
     *
     * @param status       终态（ACCEPTED / REJECTED）
     * @param handleResult 处理结论（必填）
     */
    public record AppealDecideRequest(RiskAppeal.Status status, String handleResult) {
    }
}
