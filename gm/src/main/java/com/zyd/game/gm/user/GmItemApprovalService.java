package com.zyd.game.gm.user;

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

    public GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                                 GmItemGrantService grantService, GmItemScopePolicy scopePolicy) {
        this(commandStore, approvalStore, grantService, scopePolicy, System::currentTimeMillis);
    }

    GmItemApprovalService(GmItemCommandStore commandStore, GmItemApprovalStore approvalStore,
                          GmItemGrantService grantService, GmItemScopePolicy scopePolicy,
                          LongSupplier clockMs) {
        this.commandStore = Objects.requireNonNull(commandStore, "commandStore");
        this.approvalStore = Objects.requireNonNull(approvalStore, "approvalStore");
        this.grantService = Objects.requireNonNull(grantService, "grantService");
        this.scopePolicy = Objects.requireNonNull(scopePolicy, "scopePolicy");
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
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

    private GmItemCommand decide(String approver, String commandId, GmItemApproval.Decision decision,
                                 String reason) {
        if (approver == null || approver.isBlank()) {
            throw new IllegalArgumentException("审批人不能为空");
        }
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
        long nowMs = clockMs.getAsLong();
        try {
            approvalStore.insertFinal(new GmItemApproval(0L, commandId, decision, commandId, approver,
                    command.payloadDigest(), latest.ruleSnapshot(), reason, nowMs, nowMs));
        } catch (IllegalStateException e) {
            throw new GmApprovalException("APPROVAL_ALREADY_DECIDED",
                    "命令 " + commandId + " 已被别人审批（唯一键冲突）");
        }
        return command;
    }
}
