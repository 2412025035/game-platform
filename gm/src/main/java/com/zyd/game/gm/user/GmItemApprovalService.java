package com.zyd.game.gm.user;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;

/**
 * <b>审批动作</b>：批准 / 否决一条待审批命令，并写最终证据。
 *
 * <h2>它守的四条规则</h2>
 * <ol>
 *   <li><b>审批人 ≠ 发起人</b>：同一个人点两次不是双人控制。比较的是登录名；</li>
 *   <li><b>审批人也要过发放范围</b>：能批等于能发，白名单必须同样生效；</li>
 *   <li><b>摘要冻结</b>：审批行记录<b>当前</b>命令的摘要；派发时再比对一次，
 *       审批后改载荷会被 {@link GmItemGrantService#dispatch} 拦住；</li>
 *   <li><b>只有一个最终决定</b>：由 {@code Uk_FinalCommand} 唯一键闭合，并发批准只有一个成功。</li>
 * </ol>
 *
 * <p><b>为什么批准后要立刻尝试派发</b>：待审批的命令停在 {@code ACCEPTED}，不派发就永远
 * 停在库里。批准成功后调用一次 {@code dispatch}；派发失败（对端不可达等）不会撤销批准，
 * 命令会停在可重试的状态，与普通受理失败同一条恢复路径。
 *
 * <p><b>并发</b>：无状态（只持注入的存储与时钟），可并发调用。
 */
public final class GmItemApprovalService {

    private final GmItemCommandStore commandStore;

    private final GmItemApprovalStore approvalStore;

    private final GmItemGrantService grantService;

    private final GmItemScopePolicy scopePolicy;

    private final LongSupplier clockMs;

    /** 预览出口；{@code null} = 这个部署没有预览能力（审批行不冻结定义版本，C4 退化）。 */
    private final UserItemPreviewClient previewClient;

    public GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                                 GmItemGrantService grantService, GmItemScopePolicy scopePolicy) {
        this(commandStore, approvalStore, grantService, scopePolicy, System::currentTimeMillis, null);
    }

    public GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                                 GmItemGrantService grantService, GmItemScopePolicy scopePolicy,
                                 UserItemPreviewClient previewClient) {
        this(commandStore, approvalStore, grantService, scopePolicy, System::currentTimeMillis, previewClient);
    }

    GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                          GmItemGrantService grantService, GmItemScopePolicy scopePolicy,
                          LongSupplier clockMs) {
        this(commandStore, approvalStore, grantService, scopePolicy, clockMs, null);
    }

    GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                          GmItemGrantService grantService, GmItemScopePolicy scopePolicy,
                          LongSupplier clockMs, UserItemPreviewClient previewClient) {
        this.commandStore = Objects.requireNonNull(commandStore, "commandStore");
        this.approvalStore = Objects.requireNonNull(approvalStore, "approvalStore");
        this.grantService = Objects.requireNonNull(grantService, "grantService");
        this.scopePolicy = Objects.requireNonNull(scopePolicy, "scopePolicy");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.previewClient = previewClient;
    }

    /**
     * 批准一条待审批命令并尝试派发。
     *
     * @param approver  审批人（认证会话产生）
     * @param commandId 命令身份
     * @param reason    审批意见（可空）
     * @return 推进后的命令视图
     * @throws IllegalArgumentException 命令不存在
     * @throws GmApprovalException      不是待审批 / 审批人是发起人 / 已有最终决定
     */
    public GmItemCommand approve(String approver, String commandId, String reason) {
        GmItemCommand command = decide(approver, commandId, GmItemApproval.Decision.APPROVED, reason);
        // 批准已经落库。派发失败（依赖不可用）不撤销批准：命令留在可重试状态。
        try {
            return grantService.dispatch(command.commandId());
        } catch (GmApprovalException | UserItemUnavailableException e) {
            return commandStore.find(command.commandId()).orElse(command);
        }
    }

    /**
     * 否决一条待审批命令：写最终证据并把命令终结为 {@code REJECTED}。
     *
     * @param approver  审批人
     * @param commandId 命令身份
     * @param reason    否决理由（建议必填，但这里不强制 —— 证据行会保留空值）
     * @return 终结后的命令视图
     */
    public GmItemCommand reject(String approver, String commandId, String reason) {
        GmItemCommand command = decide(approver, commandId, GmItemApproval.Decision.DENIED, reason);
        commandStore.finish(commandId, GmItemCommandStatus.REJECTED, "APPROVAL_DENIED",
                reason == null || reason.isBlank() ? "审批人否决" : reason, clockMs.getAsLong());
        return commandStore.find(commandId).orElse(command);
    }

    /** 读一条命令的最近审批证据（审批队列与详情页用）。 */
    public java.util.Optional<GmItemApproval> findLatest(String commandId) {
        return approvalStore.findLatest(commandId);
    }

    /** 审批队列：仍待审批的命令证据（最旧在前）。 */
    public java.util.List<GmItemApproval> pending(int limit) {
        return approvalStore.findPending(limit);
    }

    /**
     * 撤回（作废）一条待审批命令：写 {@code SUPERSEDED} 证据并把命令终结为 {@code CANCELLED}。
     *
     * <p>只有发起人能撤回自己的命令：审批人若要阻止它，应当<b>否决</b>（留下 DENIED 证据），
     * 而不是替发起人作废。命令一旦批准或已定案就不能撤回。
     *
     * @param actor     撤回人（认证会话产生）
     * @param commandId 命令身份
     * @param reason    撤回理由（可空）
     * @return 终结后的命令视图
     * @throws IllegalArgumentException 命令不存在
     * @throws GmApprovalException      不是待审批 / 不是发起人 / 已有最终决定
     */
    public GmItemCommand supersede(String actor, String commandId, String reason) {
        if (actor == null || actor.isBlank()) {
            throw new IllegalArgumentException("撤回人不能为空");
        }
        GmItemCommand command = commandStore.find(commandId).orElseThrow(() -> new IllegalArgumentException(
                "没有这条命令：「" + commandId + "」"));
        GmItemApproval latest = approvalStore.findLatest(commandId).orElseThrow(
                () -> new GmApprovalException("APPROVAL_NOT_REQUIRED",
                        "命令 " + commandId + " 受理时不需要审批，没有可撤回的审批"));
        if (latest.decision() != GmItemApproval.Decision.PENDING) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已有最终审批结论：" + latest.decision());
        }
        if (!actor.equals(command.operator())) {
            throw new GmApprovalException("APPROVAL_NOT_INITIATOR",
                    "只有发起人（「" + command.operator() + "」）能撤回待审批命令；审批人请用否决");
        }
        if (command.isFinal()) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已定案：" + command.status());
        }
        long nowMs = clockMs.getAsLong();
        try {
            approvalStore.insertFinal(new GmItemApproval(0L, commandId,
                    GmItemApproval.Decision.SUPERSEDED, commandId, actor, command.payloadDigest(),
                    latest.ruleSnapshot(), latest.preview(), reason, null, nowMs, nowMs));
        } catch (IllegalStateException e) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已被别人审批（唯一键冲突）");
        }
        commandStore.finish(commandId, GmItemCommandStatus.CANCELLED, "APPROVAL_SUPERSEDED",
                reason == null || reason.isBlank() ? "发起人撤回待审批命令" : reason, nowMs);
        return commandStore.find(commandId).orElse(command);
    }

    private GmItemCommand decide(String approver, String commandId, GmItemApproval.Decision decision,
                                 String reason) {
        if (approver == null || approver.isBlank()) {
            throw new IllegalArgumentException("审批人不能为空");
        }
        long nowMs = clockMs.getAsLong();
        GmItemApproval written = prepareEvidence(approver, commandId, decision, reason, nowMs, null);
        try {
            approvalStore.insertFinal(written);
        } catch (IllegalStateException e) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已被别人审批（唯一键冲突）");
        }
        return commandStore.find(commandId).orElseThrow();
    }

    /**
     * 批量批准 / 否决：一次决定多条待审批命令，<b>全或无</b>。
     *
     * <p><b>集合冻结</b>：{@code commandIds} 就是这一刻的待审集合。以下任何一条不成立，
     * 整批拒绝、一行都不写（此时还没有任何副作用）：
     * <ul>
     *   <li>非空、无重复、条数不超过 {@link #MAX_BATCH_SIZE}；</li>
     *   <li>每条命令都存在、最新证据仍是 {@code PENDING}、还没有最终决定；</li>
     *   <li>审批人 ≠ 每条的发起人，且对每条的物品都过发放范围白名单；</li>
     *   <li>批准时每条都能预览（冻结定义摘要）—— 与单条批准同一要求。</li>
     * </ul>
     * 全部校验完成后整批写入（共用同一个 {@code BatchId}）：`JdbcGmItemApprovalStore` 在一个
     * 事务里插完，任何一条唯一键冲突都会整批回滚。批准成功后逐条尝试派发；
     * 派发失败不撤销批准（与单条批准一致，命令留在可重试状态）。
     *
     * @param approver   审批人
     * @param commandIds 待审命令集合（顺序无所谓，重复会被拒绝）
     * @param decision   {@code APPROVED} 或 {@code DENIED}
     * @param reason     审批意见（可空）
     * @return 每条的最终命令视图（顺序与入参去重后一致）
     * @throws GmApprovalException 集合冻结失败 / 有命令已被决定 / 越权 / 预览失败
     */
    public List<GmItemCommand> decideBatch(String approver, List<String> commandIds,
                                          GmItemApproval.Decision decision, String reason) {
        if (approver == null || approver.isBlank()) {
            throw new IllegalArgumentException("审批人不能为空");
        }
        if (decision != GmItemApproval.Decision.APPROVED && decision != GmItemApproval.Decision.DENIED) {
            throw new IllegalArgumentException("批量审批只接受 APPROVED / DENIED：" + decision);
        }
        List<String> ids = validateBatchIds(commandIds);
        long nowMs = clockMs.getAsLong();
        // 批次号来自命令集合（排序后哈希）：同一集合重复提交得到同一个号，证据可追。
        String batchId = batchIdOf(ids, decision, nowMs);
        List<GmItemApproval> evidence = new ArrayList<>(ids.size());
        for (String commandId : ids) {
            evidence.add(prepareEvidence(approver, commandId, decision, reason, nowMs, batchId));
        }
        try {
            approvalStore.insertFinalAll(evidence);
        } catch (IllegalStateException e) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "批次里有命令已被别人审批（唯一键冲突，整批未写入）");
        }
        if (decision == GmItemApproval.Decision.DENIED) {
            for (String commandId : ids) {
                commandStore.finish(commandId, GmItemCommandStatus.REJECTED, "APPROVAL_DENIED",
                        reason == null || reason.isBlank() ? "审批人否决" : reason, nowMs);
            }
            return ids.stream().map(id -> commandStore.find(id).orElseThrow()).toList();
        }
        List<GmItemCommand> dispatched = new ArrayList<>(ids.size());
        for (String commandId : ids) {
            try {
                dispatched.add(grantService.dispatch(commandId));
            } catch (GmApprovalException | UserItemUnavailableException e) {
                dispatched.add(commandStore.find(commandId).orElseThrow());
            }
        }
        return List.copyOf(dispatched);
    }

    /** 批次条数上限：一次人工审批的可核对规模（再多就该拆开，不然「核对了每一条」只是口号）。 */
    public static final int MAX_BATCH_SIZE = 50;

    private static List<String> validateBatchIds(List<String> commandIds) {
        if (commandIds == null || commandIds.isEmpty()) {
            throw new IllegalArgumentException("批量审批至少要给一条命令");
        }
        if (commandIds.size() > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("批量审批最多 " + MAX_BATCH_SIZE + " 条，实际 "
                    + commandIds.size());
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>();
        for (String id : commandIds) {
            if (id == null || id.isBlank()) {
                throw new IllegalArgumentException("批量审批里有空的 commandId");
            }
            if (!unique.add(id)) {
                throw new IllegalArgumentException("批量审批里有重复的 commandId：「" + id + "」");
            }
        }
        List<String> sorted = new ArrayList<>(unique);
        sorted.sort(String::compareTo);
        return sorted;
    }

    /** 批次号：{@code B} + 集合摘要前 16 位 + 时刻，便于在证据表里按批次追查。 */
    private static String batchIdOf(List<String> sortedIds, GmItemApproval.Decision decision, long nowMs) {
        String canonical = decision.name() + "|" + String.join(",", sortedIds);
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8));
            return "B" + HexFormat.of().formatHex(digest).substring(0, 16) + "-" + nowMs;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("运行时缺少 SHA-256", e);
        }
    }

    /**
     * 校验一条命令并组装它的最终证据（<b>不写入</b>）：单条与批量共用，
     * 保证「什么情况下可以批准/否决」只有一份判断。
     *
     * @param batchId 批次号；单条审批为 {@code null}
     * @return 待写入的证据行
     */
    private GmItemApproval prepareEvidence(String approver, String commandId,
                                           GmItemApproval.Decision decision, String reason, long nowMs,
                                           String batchId) {
        GmItemCommand command = commandStore.find(commandId).orElseThrow(() -> new IllegalArgumentException(
                "没有这条命令：「" + commandId + "」"));
        GmItemApproval latest = approvalStore.findLatest(commandId).orElseThrow(
                () -> new GmApprovalException("APPROVAL_NOT_REQUIRED",
                        "命令 " + commandId + " 受理时不需要审批，没有可批准的对象"));
        if (latest.decision() != GmItemApproval.Decision.PENDING) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已有最终审批结论：" + latest.decision());
        }
        if (approver.equals(command.operator())) {
            throw new GmApprovalException("APPROVAL_SELF_NOT_ALLOWED",
                    "审批人不能是发起人（「" + approver + "」）：双人控制要求另一个人");
        }
        // 能批等于能发：审批人同样要过发放范围白名单。
        scopePolicy.check(approver, command.userId(), command.items());
        GmItemApproval.Preview preview = decision == GmItemApproval.Decision.APPROVED
                ? freezePreview(command)
                : latest.preview();
        return new GmItemApproval(0L, commandId, decision, commandId, approver, command.payloadDigest(),
                latest.ruleSnapshot(), preview, reason, batchId, nowMs, nowMs);
    }

    /**
     * 批准前冻结预览上下文（定义摘要、缓存实例与修订、投递路径）。
     *
     * <p><b>拿不到预览就拒绝批准</b>（如果这个部署配了预览出口）：批准一个「不知道定义版本」的
     * 载荷，等于把 C4 的残余漏洞留在原地 —— 而审批人此刻正以为自己做过了核对。
     * 只有整个部署没有预览能力（{@code previewClient == null}，例如未配游戏服地址）时，
     * 才退化为旧行为（不冻结上下文），由派发侧照常执行。
     *
     * @param command 待审批命令
     * @return 冻结的上下文；{@code null} = 这个部署没有预览能力
     * @throws GmApprovalException 预览不可用或被业务拒绝（不批准，命令保持 PENDING）
     */
    private GmItemApproval.Preview freezePreview(GmItemCommand command) {
        if (previewClient == null) {
            return null;
        }
        UserItemPreviewView view;
        try {
            view = previewClient.preview(command.userId(), command.reason(), command.items());
        } catch (UserItemUnavailableException e) {
            throw new GmApprovalException("APPROVAL_PREVIEW_UNAVAILABLE",
                    "无法预览这条命令（" + e.reason() + "）：不能在不清楚物品定义版本的情况下批准；"
                            + e.getMessage());
        }
        if (!view.usableForApproval()) {
            throw new GmApprovalException("APPROVAL_PREVIEW_REJECTED",
                    "预览没有给出可用的定义摘要（" + view.outcome() + " / " + view.resultCode() + "）："
                            + view.message());
        }
        return new GmItemApproval.Preview(view.deliveryPath(), view.cacheInstanceId(),
                view.cacheRevision(), view.definitionDigest());
    }
}
