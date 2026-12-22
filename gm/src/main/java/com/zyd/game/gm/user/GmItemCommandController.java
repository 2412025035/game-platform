package com.zyd.game.gm.user;

import java.util.List;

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
 * 物品发放命令的预览、确认、查询与推进（{@code /api/gm/item-commands}）。
 *
 * <h2>它只做三件事</h2>
 * 取操作员（来自认证会话）→ 交给 {@link GmItemGrantService} → 把结论原样返回。
 * 它<b>不做</b>：生成命令身份（服务里生成一次并落库）、直连玩家库（只经 RPC）、
 * 缓存状态（页面的状态必须来自库里的那一行）。
 *
 * <h2>两步写：先预览、再确认</h2>
 * 新的发放必须走 {@code POST /preview}（向用户所有者取真实预览并持久化待确认草稿）
 * → {@code POST /{commandId}/confirm}（回传预览摘要，条件更新后尝试派发）。
 * 旧的直接 {@code POST /api/gm/item-commands} 不再受理，固定回 {@code PREVIEW_REQUIRED}，
 * 不能成为绕过预览/二次确认的隐藏入口。
 *
 * <h2>失败映射</h2>
 * <ul>
 *   <li><b>503</b>：管理库或对端不可用（预览/受理意图无处落盘 / 无法派发）。用 503 而不是 500 ——
 *       这是依赖不可用，要修的东西不在 GM 代码里；</li>
 *   <li><b>400</b>：参数非法（数量非正、项数超限、userId 非正）；</li>
 *   <li><b>403</b>：越权（范围白名单）；</li>
 *   <li><b>404</b>：按 id 查询/确认时命令不存在；</li>
 *   <li><b>409</b>：审批门禁或预览状态冲突（{@code PREVIEW_REQUIRED} / {@code PREVIEW_EXPIRED} /
 *       {@code PREVIEW_DIGEST_MISMATCH} 等，机器可读 {@code reason}）。</li>
 * </ul>
 * <b>业务拒绝不是 HTTP 错误</b>：它体现在返回体的 {@code status=REJECTED} 与 {@code resultCode} 上。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm/item-commands")
public class GmItemCommandController {

    private final GmItemGrantService service;

    private final GmItemScopePolicy scopePolicy;

    public GmItemCommandController(GmItemGrantService service, GmItemScopePolicy scopePolicy) {
        this.service = service;
        this.scopePolicy = scopePolicy;
    }

    /**
     * 旧的一步直接提交：<b>固定拒绝</b>，要求先预览再确认。
     *
     * <p>保留这个路径是为了让仍在调用旧接口的客户端/脚本得到机器可读的 {@code PREVIEW_REQUIRED}，
     * 而不是被静默改造成「已预览」或「已执行」。不产生任何行或资产副作用。
     */
    @PostMapping
    public GmItemCommand grant(@RequestBody(required = false) GmItemGrantRequest request,
                               Authentication authentication) {
        requireOperator(authentication);
        throw new GmApprovalException("PREVIEW_REQUIRED",
                "直接提交已停用：请先调用 POST /api/gm/item-commands/preview 生成预览，"
                        + "核对后再调用 POST /api/gm/item-commands/{commandId}/confirm 确认执行");
    }

    /**
     * 生成发放预览（只读演算 + 持久化待确认草稿）。
     *
     * <p><b>顺序</b>：先过发放范围（白名单），再请求所有者预览。越权必须在产生任何副作用之前
     * 变成 403 —— 既不落 GM 命令行，也不向游戏服发起预览。
     *
     * @param request        目标用户、原因、物品
     * @param authentication 当前认证（操作员由它产生）
     * @return 预览结果（{@code confirmable=true} 时带 commandId / previewDigest / expiresAtMs）
     */
    @PostMapping("/preview")
    public GmItemPreview preview(@RequestBody GmItemGrantRequest request, Authentication authentication) {
        if (request == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "缺少请求体");
        }
        String operator = requireOperator(authentication);
        service.validatePreviewRequest(operator, request.userId(), request.reason(), request.items());
        scopePolicy.check(operator, request.userId(), request.items());
        return service.preview(operator, request.userId(), request.reason(), request.items());
    }

    /**
     * 二次确认一条待确认预览并同步尝试派发。
     *
     * @param commandId      预览返回的命令 id
     * @param request        必须回传 {@code previewDigest}
     * @param authentication 当前认证（确认人由它产生，需再次过范围白名单）
     * @return 命令视图（可能是 COMMITTED / REJECTED / UNKNOWN / PROCESSING）
     */
    @PostMapping("/{commandId}/confirm")
    public GmItemCommand confirm(@PathVariable("commandId") String commandId,
                                 @RequestBody(required = false) ConfirmRequest request,
                                 Authentication authentication) {
        String operator = requireOperator(authentication);
        if (request == null || request.previewDigest() == null || request.previewDigest().isBlank()) {
            throw new IllegalArgumentException("缺少 previewDigest：确认必须回传预览返回的摘要");
        }
        GmItemCommand command = service.find(commandId).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "没有这条命令：「" + commandId + "」"));
        // 确认同样要过范围白名单：用命令自己的 userId/items，防止低权限操作员确认别人的命令。
        scopePolicy.check(operator, command.userId(), command.items());
        return service.confirm(operator, commandId, request.previewDigest());
    }

    /** 二次确认请求体。 */
    public record ConfirmRequest(String previewDigest) {
    }

    /** 按命令身份查结果。 */
    @GetMapping("/{commandId}")
    public GmItemCommand find(@PathVariable("commandId") String commandId) {
        return service.find(commandId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                "没有这条命令：「" + commandId + "」"));
    }

    /**
     * 按原身份推进（重试）。
     *
     * <p>终态命令直接返回、不会重发；{@code PROCESSING} 且租约未过期时也不会重发 ——
     * 返回的是「别人正在推进」。这两条都由 {@link GmItemGrantService#dispatch} 保证。
     *
     * <p><b>为什么重试也要过范围校验</b>：重试推进的是<b>一条已经存在的命令</b>。
     * 只校验新请求时，低权限操作员只要知道 {@code commandId} 就能推进高权限命令 ——
     * 限制等于没有。所以这里用那条命令自己的 items 过一遍白名单。
     */
    @PostMapping("/{commandId}/retry")
    public GmItemCommand retry(@PathVariable("commandId") String commandId, Authentication authentication) {
        String operator = requireOperator(authentication);
        GmItemCommand command = service.find(commandId).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "没有这条命令：「" + commandId + "」"));
        scopePolicy.check(operator, command.userId(), command.items());
        return service.dispatch(commandId);
    }

    /**
     * 列出尚未定案的命令（启动恢复与「有没有卡住的命令」看这里）。
     *
     * @param limit 最多返回几条（默认 100）
     * @return 最旧的在前
     */
    @GetMapping
    public List<GmItemCommand> unfinished(@RequestParam(name = "limit", defaultValue = "100") int limit) {
        return service.findUnfinished(limit);
    }

    /** 依赖不可用 → 503（原因码区分要修什么）。 */
    @ExceptionHandler(UserItemUnavailableException.class)
    public ResponseEntity<GmUserItemController.UserItemError> unavailable(UserItemUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new GmUserItemController.UserItemError(e.reason(), e.getMessage()));
    }

    /** 参数非法 → 400（此时一个字节都没有落库）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<GmUserItemController.UserItemError> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(new GmUserItemController.UserItemError("BAD_REQUEST", e.getMessage()));
    }

    /**
     * 审批门禁拒绝 → 409。
     *
     * <p>不是 400（请求本身合法）、不是 403（不是权限问题，是同意的载荷/状态不对）：
     * 409 表示「与当前资源状态冲突」，客户端应刷新命令与审批状态后再决定。
     */
    @ExceptionHandler(GmApprovalException.class)
    public ResponseEntity<GmUserItemController.UserItemError> approvalConflict(GmApprovalException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new GmUserItemController.UserItemError(e.reason(), e.getMessage()));
    }

    /**
     * 越权 → 403（请求本身没问题，是操作员的范围不允许）。
     *
     * <p>不并进 400：客户端与运维看到 403 才会去改授权，看到 400 只会去改请求。
     * 也不并进 503（那是依赖不可用）。
     */
    @ExceptionHandler(GmItemScopeException.class)
    public ResponseEntity<GmUserItemController.UserItemError> scopeDenied(GmItemScopeException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(new GmUserItemController.UserItemError(e.reasonCode(), e.getMessage()));
    }

    /**
     * 操作员必须来自认证会话。
     *
     * <p>匿名认证的 {@code isAuthenticated()} 也是 true，所以要单独判 —— 否则匿名访问会被记成
     * 「一个叫 anonymousUser 的操作员」，之后按操作员追责会凭空多出一个账号。
     */
    private static String requireOperator(Authentication authentication) {
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getName() == null
                || authentication.getName().isBlank()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "发放必须由已认证的操作员发起（操作员进审计，不接受请求体里的身份）");
        }
        return authentication.getName();
    }
}
