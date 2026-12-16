package com.zyd.game.gm.user;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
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
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.gm.audit.AuditEntry;
import com.zyd.game.gm.audit.AuditOutcome;
import com.zyd.game.gm.audit.AuditStore;

import jakarta.servlet.http.HttpServletRequest;

/**
 * 审批与阈值规则的接口。
 *
 * <table>
 * <caption>接口一览</caption>
 * <tr><th>方法</th><th>路径</th><th>角色</th><th>作用</th></tr>
 * <tr><td>POST</td><td>{@code /api/gm/item-commands/{id}/approve}</td><td>{@code GM_APPROVER}</td>
 *     <td>批准并尝试派发</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/item-commands/{id}/reject}</td><td>{@code GM_APPROVER}</td>
 *     <td>否决并终结命令</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/approval-rules}</td><td>{@code GM_VIEWER}</td><td>列规则</td></tr>
 * <tr><td>GET</td><td>{@code /api/gm/approval-rules/export}</td><td>{@code GM_VIEWER}</td>
 *     <td>导出 {@code .jsonl}</td></tr>
 * <tr><td>POST</td><td>{@code /api/gm/approval-rules/import}</td><td>{@code GM_RULE_ADMIN}</td>
 *     <td>整体替换（严格校验，写审计含 sha256）</td></tr>
 * </table>
 *
 * <p><b>导入是整体替换</b>：校验全部通过才写，任何一行不合法就 400 且一行都不写。
 * 部分导入会让规则表停在「一半新一半旧」的状态。
 *
 * <p><b>并发</b>：控制器无状态。
 */
@RestController
@RequestMapping("/api/gm")
public class GmApprovalController {

    private final GmItemApprovalService approvalService;

    private final GmApprovalRuleStore ruleStore;

    private final GmItemCommandStore commandStore;

    private final ObjectProvider<AuditStore> auditStore;

    public GmApprovalController(GmItemApprovalService approvalService, GmApprovalRuleStore ruleStore,
                                GmItemCommandStore commandStore, ObjectProvider<AuditStore> auditStore) {
        this.approvalService = approvalService;
        this.ruleStore = ruleStore;
        this.commandStore = commandStore;
        this.auditStore = auditStore;
    }

    /** 批准一条待审批命令（批准后尝试派发）。 */
    @PostMapping("/item-commands/{commandId}/approve")
    public GmItemCommand approve(@PathVariable("commandId") String commandId,
                                 @RequestBody(required = false) ApprovalDecisionRequest request,
                                 Authentication authentication) {
        String approver = requireOperator(authentication);
        return approvalService.approve(approver, commandId, request == null ? null : request.reason());
    }

    /** 否决一条待审批命令（命令终结，不派发）。 */
    @PostMapping("/item-commands/{commandId}/reject")
    public GmItemCommand reject(@PathVariable("commandId") String commandId,
                                @RequestBody(required = false) ApprovalDecisionRequest request,
                                Authentication authentication) {
        String approver = requireOperator(authentication);
        return approvalService.reject(approver, commandId, request == null ? null : request.reason());
    }

    /** 发起人撤回自己待审批的命令（写 SUPERSEDED 证据，命令终结为 CANCELLED）。 */
    @PostMapping("/item-commands/{commandId}/supersede")
    public GmItemCommand supersede(@PathVariable("commandId") String commandId,
                                   @RequestBody(required = false) ApprovalDecisionRequest request,
                                   Authentication authentication) {
        String actor = requireOperator(authentication);
        return approvalService.supersede(actor, commandId, request == null ? null : request.reason());
    }

    /**
     * 批量批准：一次批准一组待审命令（全或无）。
     *
     * <p>集合就是这次请求里的 {@code commandIds}：其中任何一条已不是待审（别人批过、
     * 被撤回、摘要变了）整批拒绝，不写任何证据。
     */
    @PostMapping("/item-commands/approve-batch")
    public List<GmItemCommand> approveBatch(@RequestBody(required = false) BatchDecisionRequest request,
                                            Authentication authentication) {
        String approver = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（commandIds 必填）");
        }
        return approvalService.decideBatch(approver, request.commandIds(),
                GmItemApproval.Decision.APPROVED, request.reason());
    }

    /** 批量否决：同批准，但把整批命令终结为 REJECTED（不派发）。 */
    @PostMapping("/item-commands/reject-batch")
    public List<GmItemCommand> rejectBatch(@RequestBody(required = false) BatchDecisionRequest request,
                                           Authentication authentication) {
        String approver = requireOperator(authentication);
        if (request == null) {
            throw new IllegalArgumentException("缺少请求体（commandIds 必填）");
        }
        return approvalService.decideBatch(approver, request.commandIds(),
                GmItemApproval.Decision.DENIED, request.reason());
    }

    /** 读一条命令的最近审批证据（详情页 / 审批队列）。 */
    @GetMapping("/item-commands/{commandId}/approval")
    public GmItemApproval approval(@PathVariable("commandId") String commandId) {
        return approvalService.findLatest(commandId).orElseThrow(() -> new ResponseStatusException(
                HttpStatus.NOT_FOUND, "命令 " + commandId + " 没有审批记录"));
    }

    /**
     * 审批队列：仍待审批的命令 + 冻结载荷 + 审批证据。
     *
     * <p><b>为什么一次返回命令全文</b>：审批人不能只看 commandId 就批准。
     * 返回体里带完整意图（物品行、目标用户、原因、操作员、摘要），页面据此展示。
     *
     * @param limit 最多几条（默认 100）
     * @return 最旧的待审批在前
     */
    @GetMapping("/approval-queue")
    public List<ApprovalQueueEntry> approvalQueue(
            @RequestParam(name = "limit", defaultValue = "100") int limit) {
        return approvalService.pending(limit).stream()
                .map(approval -> new ApprovalQueueEntry(
                        commandStore.find(approval.commandId()).orElse(null), approval))
                .filter(entry -> entry.command() != null)
                .toList();
    }

    /** 列全部规则（含停用）。 */
    @GetMapping("/approval-rules")
    public List<GmApprovalRule> rules() {
        return ruleStore.findAll();
    }

    /** 导出规则为 {@code .jsonl}（备份 / diff 用）。 */
    @GetMapping("/approval-rules/export")
    public ResponseEntity<String> export() {
        String body = GmApprovalRuleJsonl.write(ruleStore.findAll());
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"approval-rules.jsonl\"")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    /**
     * 整体替换规则（上传 {@code .jsonl} 或直接给文本）。
     *
     * @param file           上传的文件（与 {@code body} 二选一）
     * @param body           规则文本（与 {@code file} 二选一）
     * @param authentication 当前认证
     * @param request        请求（取路径写审计）
     * @return 写入后的规则
     */
    @PostMapping(value = "/approval-rules/import", consumes = {MediaType.MULTIPART_FORM_DATA_VALUE,
            MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_PLAIN_VALUE})
    public List<GmApprovalRule> importRules(@RequestParam(name = "file", required = false) MultipartFile file,
                                            @RequestBody(required = false) String body,
                                            Authentication authentication,
                                            HttpServletRequest request) throws IOException {
        String operator = requireOperator(authentication);
        boolean hasFile = file != null && !file.isEmpty();
        boolean hasBody = body != null && !body.isBlank();
        if (hasFile && hasBody) {
            throw new IllegalArgumentException("file 与 body 只能给一个");
        }
        if (!hasFile && !hasBody) {
            throw new IllegalArgumentException("要给一个 file（上传 .jsonl）或 body（规则文本）");
        }
        String text = hasFile ? new String(file.getBytes(), StandardCharsets.UTF_8) : body;
        List<GmApprovalRule.Draft> drafts = GmApprovalRuleJsonl.parse(text);
        List<GmApprovalRule> written = ruleStore.replaceAll(drafts, operator, System.currentTimeMillis());
        auditImport(operator, request, sha256Hex(text), drafts.size());
        return written;
    }

    private static String sha256Hex(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行时缺少 SHA-256", e);
        }
    }

    /**
     * 规则导入单独写一条审计：{@code AuditFilter} 只记路径与方法，不记请求体，
     * 而「这次导入的到底是哪份文件」必须能回答。只记摘要与行数，不复制内容本身。
     */
    private void auditImport(String operator, HttpServletRequest request, String sha256, int lines) {
        AuditStore store = auditStore == null ? null : auditStore.getIfAvailable();
        if (store == null) {
            return;
        }
        try {
            store.append(new AuditEntry(System.currentTimeMillis(), operator, "POST",
                    request == null ? "/api/gm/approval-rules/import" : request.getRequestURI(),
                    200, AuditOutcome.OK, 0, request == null ? "?" : request.getRemoteAddr(), null,
                    "approval-rules import lines=" + lines + " sha256=" + sha256));
        } catch (RuntimeException ignored) {
            // 与 AuditFilter 同一约定：审计失败不改变已经成功的导入。
        }
    }

    /** 参数非法 / 规则文件不合法 → 400（此时一行都没写）。 */
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(Map.of("reason", "BAD_REQUEST", "message", String.valueOf(e.getMessage())));
    }

    /** 审批门禁冲突 → 409。 */
    @ExceptionHandler(GmApprovalException.class)
    public ResponseEntity<Map<String, String>> approvalConflict(GmApprovalException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("reason", e.reason(), "message", String.valueOf(e.getMessage())));
    }

    /** 越权 → 403。 */
    @ExceptionHandler(GmItemScopeException.class)
    public ResponseEntity<Map<String, String>> scopeDenied(GmItemScopeException e) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(Map.of("reason", e.reasonCode(), "message", String.valueOf(e.getMessage())));
    }

    /** 依赖不可用 → 503。 */
    @ExceptionHandler(UserItemUnavailableException.class)
    public ResponseEntity<Map<String, String>> unavailable(UserItemUnavailableException e) {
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
     * 审批决定请求体。
     *
     * @param reason 审批意见（可空）
     */
    public record ApprovalDecisionRequest(String reason) {
    }

    /**
     * 批量审批请求体。
     *
     * @param commandIds 待审命令集合（非空、无重复、最多 {@code MAX_BATCH_SIZE} 条）
     * @param reason     审批意见（可空）
     */
    public record BatchDecisionRequest(List<String> commandIds, String reason) {
    }

    /**
     * 审批队列的一行：命令全文 + 当前待审批证据。
     *
     * @param command  命令（完整意图，审批人据此判断）
     * @param approval 待审批证据（含命中规则快照）
     */
    public record ApprovalQueueEntry(GmItemCommand command, GmItemApproval approval) {
    }
}
