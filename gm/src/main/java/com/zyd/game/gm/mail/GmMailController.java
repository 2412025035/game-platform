package com.zyd.game.gm.mail;

import java.util.List;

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

import com.zyd.game.gm.user.GmItemScopeException;
import com.zyd.game.gm.user.GmUserItemController;

/**
 * 邮件接口（{@code /api/gm/mails}）：发信、撤回、查询。
 *
 * <p><b>三个动作的语义</b>：
 * <ul>
 *   <li>{@code POST} —— 写一封邮件（<b>不碰玩家库存</b>，玩家领取时才加物品）；</li>
 *   <li>{@code POST /{mailId}/withdraw} —— 撤回（只能撤未领取的；系统公告类型不允许）；</li>
 *   <li>{@code GET} / {@code GET /{mailId}} —— 查询。</li>
 * </ul>
 *
 * <p><b>失败映射</b>：400 参数非法；403 发放范围不允许（{@link GmItemScopeException}）；
 * 404 邮件不存在；409 业务拒绝（邮箱满 / 类型不可撤回 / 已领取）。
 * 这里刻意<b>不</b>把业务拒绝并进 400：客户端看到 409 才会去「让玩家领取 / 改状态」，
 * 看到 400 只会去改请求体。
 *
 * <p><b>只在 {@code gm.mail.enabled=true} 时注册</b>：未开启时这个路径不存在（404）。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/mails")
@ConditionalOnProperty(name = "gm.mail.enabled", havingValue = "true")
public class GmMailController {

    private final GmMailService service;
    private final GmDirectMailService directService;
    private final GmBroadcastMailService broadcastService;

    public GmMailController(GmMailService service, GmDirectMailService directService,
                            GmBroadcastMailService broadcastService) {
        this.service = service;
        this.directService = directService;
        this.broadcastService = broadcastService;
    }

    /**
     * 发一封邮件。
     *
     * @param request        收件人、类型、内容、附件、原因、可选过期时刻
     * @param authentication 当前认证（操作员由它产生，不接受请求体里的身份）
     */
    @PostMapping
    public GmMailView send(@RequestBody GmMailRequest request, Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体");
        }
        return service.send(requireOperator(authentication), request);
    }

    /** 指定玩家直接经 RPC 投递，不写 outbox；逐人返回结果。 */
    @PostMapping("/direct")
    public GmDirectMailView sendDirect(@RequestBody GmDirectMailRequest request,
                                       Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体");
        }
        return directService.send(requireOperator(authentication), request);
    }

    /** 创建全服/区服模板；同一 operator + requestKey 幂等。 */
    @PostMapping("/broadcasts")
    public GmBroadcastMailView createBroadcast(@RequestBody GmBroadcastMailRequest request,
                                               Authentication authentication) {
        return broadcastService.create(requireOperator(authentication), request);
    }

    /** 停止领取；不追回已领取物品。 */
    @PostMapping("/broadcasts/{broadcastId}/terminate")
    public GmBroadcastMailView terminateBroadcast(@PathVariable("broadcastId") long broadcastId) {
        return broadcastService.terminate(broadcastId);
    }

    @GetMapping("/broadcasts/zones")
    public List<GmMailZoneDirectory.ZoneOption> broadcastZones() {
        return broadcastService.zones();
    }

    @GetMapping("/broadcasts/units")
    public List<GmMailZoneDirectory.UnitOption> broadcastUnits() {
        return broadcastService.units();
    }

    /** 撤回一封未领取的邮件（{@code outboxId} = 受理行 id）。 */
    @PostMapping("/{outboxId}/withdraw")
    public GmMailView withdraw(@PathVariable("outboxId") long outboxId) {
        return service.withdraw(outboxId);
    }

    /** 某个玩家的邮件列表（未撤回、未过期；已领取的仍显示）。 */
    @GetMapping
    public List<GmMailView> listFor(@RequestParam("userId") long userId,
                                    @RequestParam(name = "limit", defaultValue = "50") int limit) {
        return service.listFor(userId, limit);
    }

    /** 按受理身份查一封。 */
    @GetMapping("/{outboxId}")
    public GmMailView find(@PathVariable("outboxId") long outboxId) {
        return service.find(outboxId).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "没有这条邮件：「" + outboxId + "」"));
    }

    /** 发放范围不允许 → 403（请求没错，是操作员的范围不够）。 */
    @ExceptionHandler(GmItemScopeException.class)
    public ResponseEntity<GmUserItemController.UserItemError> scopeDenied(GmItemScopeException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new GmUserItemController.UserItemError(e.reasonCode(), e.getMessage()));
    }

    /** 区服目录等运行依赖未配置 → 503，而不是 400 或误报成 ALL。 */
    @ExceptionHandler(IllegalStateException.class)
    public ResponseEntity<GmUserItemController.UserItemError> unavailable(IllegalStateException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new GmUserItemController.UserItemError("MAIL_DEPENDENCY_UNAVAILABLE", e.getMessage()));
    }

    @ExceptionHandler(GmMailRejectedException.class)
    public ResponseEntity<GmUserItemController.UserItemError> rejected(GmMailRejectedException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new GmUserItemController.UserItemError(e.reasonCode(), e.getMessage()));
    }

    /** 参数非法 / 邮件不存在 → 400（不存在由服务层抛 {@link IllegalArgumentException}）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<GmUserItemController.UserItemError> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new GmUserItemController.UserItemError("BAD_REQUEST", e.getMessage()));
    }

    /** 操作员必须来自认证会话（匿名认证的 isAuthenticated() 也是 true，要单独判）。 */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "发邮件必须由已认证的操作员发起（操作员进审计，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
