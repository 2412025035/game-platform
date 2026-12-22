package com.zyd.game.gm.user;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * <b>GM 侧物品发放的受理状态机</b>：先落意图、再派发、最后写结果。
 *
 * <h2>顺序不能改</h2>
 * <ol>
 *   <li><b>写意图</b>（{@link GmItemCommandStatus#ACCEPTED}）—— 必须在派发之前。
 *       反过来（先发后记）会让「已发出去、记录没写成」变成一笔无人知道的资产变更；</li>
 *   <li><b>领取派发权</b>（{@code ACCEPTED}/{@code UNKNOWN}/租约过期的 {@code PROCESSING}
 *       → {@code PROCESSING}）—— 一条条件 UPDATE，两个操作员同时点重试时只有一方领到；</li>
 *   <li><b>派发</b> → 按对端结论写 {@code COMMITTED} / {@code REJECTED} / {@code UNKNOWN}。</li>
 * </ol>
 *
 * <h2>为什么命令身份由这里生成一次</h2>
 * {@code commandId} 是判重的唯一依据。生成一次、落库、之后每次重试都复用它；
 * 若在重试时重新生成，对端会把每次重试当成一条新命令 —— 多发不会报错，只会静默多发。
 *
 * <h2>未定案（{@code UNKNOWN}）不自动重发</h2>
 * 超时/连接中断时请求可能已经到达并被提交。{@link #dispatch} 允许<b>按原身份</b>再发一次
 * （对端按 {@code commandId} 判重，所以重发不会多发），但「自动」这件事留给运维：
 * 启动时不自动重放，只通过 {@link #findUnfinished} 列出待处理命令。
 *
 * <p><b>并发</b>：本类无状态（只持注入的存储、客户端与时钟），可被并发调用；
 * 同一 {@code commandId} 的并发推进由 {@link GmItemCommandStore#claimForDispatch} 闭合。
 */
public final class GmItemGrantService {

    /**
     * 派发租约：{@code PROCESSING} 超过这么久可以被重新领取。
     *
     * <p>它同时是「上一个执行者可能还活着」的容忍窗口。取得比单次 RPC 超时（2 秒）
     * 大得多，是为了不把「对端慢」误判成「执行者死了」—— 后者会触发第二次派发，
     * 而第二次派发只靠对端判重兜底。
     */
    public static final long DEFAULT_LEASE_MS = 60_000L;

    /** 取待处理命令时的默认条数。 */
    public static final int DEFAULT_PENDING_LIMIT = 100;

    private static final DateTimeFormatter ID_TIME =
            DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC);

    private final GmItemCommandStore store;

    private final UserItemGrantClient client;

    private final GmApprovalRuleStore ruleStore;

    private final GmItemApprovalStore approvalStore;

    private final boolean defaultRequireApproval;

    private final LongSupplier clockMs;

    private final Supplier<String> commandIdSupplier;

    private final long leaseMs;

    /** 所有者预览出口；{@code null} = 本部署没有预览能力（新确认流程不可用）。 */
    private final UserItemPreviewClient previewClient;

    /**
     * 生产构造：系统时钟、随机命令身份、默认租约。
     *
     * @param store                 受理存储（不可为空；没有它不允许发放）
     * @param client                发放出口（不可为空；未配置对端时由占位实现抛「未配置」）
     * @param ruleStore             审批阈值规则的唯一来源（不可为空；读失败 = 拒绝写操作）
     * @param approvalStore         审批证据存储（不可为空）
     * @param defaultRequireApproval 没有规则命中时是否默认要求审批
     */
    public GmItemGrantService(GmItemCommandStore store, UserItemGrantClient client,
                              GmApprovalRuleStore ruleStore, GmItemApprovalStore approvalStore,
                              boolean defaultRequireApproval) {
        this(store, client, ruleStore, approvalStore, defaultRequireApproval, System::currentTimeMillis,
                () -> "gm-" + ID_TIME.format(Instant.now()) + "-"
                        + UUID.randomUUID().toString().substring(0, 8),
                DEFAULT_LEASE_MS, null);
    }

    /** 生产构造（带所有者预览出口）。 */
    public GmItemGrantService(GmItemCommandStore store, UserItemGrantClient client,
                              GmApprovalRuleStore ruleStore, GmItemApprovalStore approvalStore,
                              boolean defaultRequireApproval, UserItemPreviewClient previewClient) {
        this(store, client, ruleStore, approvalStore, defaultRequireApproval, System::currentTimeMillis,
                () -> "gm-" + ID_TIME.format(Instant.now()) + "-"
                        + UUID.randomUUID().toString().substring(0, 8),
                DEFAULT_LEASE_MS, previewClient);
    }

    /** 用例入口：注入时钟、命令身份与租约，让「重试」「租约过期」可被确定性地测到。 */
    GmItemGrantService(GmItemCommandStore store, UserItemGrantClient client,
                       GmApprovalRuleStore ruleStore, GmItemApprovalStore approvalStore,
                       boolean defaultRequireApproval, LongSupplier clockMs,
                       Supplier<String> commandIdSupplier, long leaseMs) {
        this(store, client, ruleStore, approvalStore, defaultRequireApproval, clockMs,
                commandIdSupplier, leaseMs, null);
    }

    /** 用例入口（带预览出口）。 */
    GmItemGrantService(GmItemCommandStore store, UserItemGrantClient client,
                       GmApprovalRuleStore ruleStore, GmItemApprovalStore approvalStore,
                       boolean defaultRequireApproval, LongSupplier clockMs,
                       Supplier<String> commandIdSupplier, long leaseMs,
                       UserItemPreviewClient previewClient) {
        this.store = Objects.requireNonNull(store, "store");
        this.client = Objects.requireNonNull(client, "client");
        this.ruleStore = Objects.requireNonNull(ruleStore, "ruleStore");
        this.approvalStore = Objects.requireNonNull(approvalStore, "approvalStore");
        this.defaultRequireApproval = defaultRequireApproval;
        this.clockMs = Objects.requireNonNull(clockMs, "clockMs");
        this.commandIdSupplier = Objects.requireNonNull(commandIdSupplier, "commandIdSupplier");
        if (leaseMs <= 0) {
            throw new IllegalArgumentException("leaseMs 必须为正：" + leaseMs);
        }
        this.leaseMs = leaseMs;
        this.previewClient = previewClient;
    }

    /**
     * 受理并派发一次发放。
     *
     * <p>意图先落库（{@code ACCEPTED}）再派发。派发失败不会让这次受理消失：
     * 命令留在库里，运维可以用 {@link #dispatch} 按原身份推进。
     *
     * @param operator 操作员（GM 认证会话产生，不由请求体决定）
     * @param userId   目标用户
     * @param reason   变更原因
     * @param items    物品（至少一项，数量为正）
     * @return 派发后的命令视图（可能是 {@code COMMITTED} / {@code REJECTED} / {@code UNKNOWN} /
     *         仍为 {@code PROCESSING}）
     * @throws IllegalArgumentException 参数不合法（此时一个字节都没有落库）
     * @throws UserItemUnavailableException 管理库不可用（受理意图无处落盘，不允许派发）
     */
    public GmItemCommand submit(String operator, long userId, String reason, List<GmItemCommand.Row> items) {
        long nowMs = clockMs.getAsLong();
        GmItemCommand command = GmItemCommand.accepted(commandIdSupplier.get(), operator, userId,
                reason, items, nowMs);
        // 先判定要不要审批：规则读不出来就抛（fail-closed），此时一个字节都没落库。
        GmApprovalDecider.Decision decision = new GmApprovalDecider(ruleStore.findAll(),
                defaultRequireApproval).decide(command.items());
        // 先落意图：这一行存在之后，「已受理」才是可恢复的事实。
        store.insert(command);
        if (decision.requireApproval()) {
            // 待审批：写证据后停在这里，不派发。派发门禁（dispatch）会再检查一次。
            approvalStore.insertPending(new GmItemApproval(0L, command.commandId(),
                    GmItemApproval.Decision.PENDING, null, null, command.payloadDigest(),
                    decision.ruleSnapshot(), null, null, null, nowMs, null));
            return command;
        }
        return dispatch(command.commandId());
    }

    /**
     * 生成一份可确认的发放预览（<b>不产生任何资产副作用</b>）。
     *
     * <p>经所有者 {@code user.item.preview} 取得当前余额、定义摘要、投递路径与逐项演算结果：
     * 可执行时把完整预览以 {@code PREVIEW} 状态落库并返回 {@code commandId} 与预览摘要；
     * 业务拒绝（例如一件都发不出去）只返回说明、<b>不落库</b>，因此不能被确认。
     *
     * @param operator 操作员（认证会话产生）
     * @param userId   目标用户
     * @param reason   变更原因
     * @param items    完整意图
     * @return 预览结果（含 commandId / previewDigest / 有效期）
     * @throws IllegalArgumentException   参数非法（一个字节都不写、也不请求预览）
     * @throws UserItemUnavailableException 未配置预览出口 / 对端不可达 / 管理库不可用
     */
    public GmItemPreview preview(String operator, long userId, String reason, List<GmItemCommand.Row> items) {
        validatePreviewRequest(operator, userId, reason, items);
        long nowMs = clockMs.getAsLong();
        String commandId = commandIdSupplier.get();
        String payloadDigest = GmItemCommand.digestOf(userId, reason, items);
        UserItemPreviewClient previews = previewClient;
        if (previews == null) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_NOT_CONFIGURED,
                    "本进程未配置游戏服预览出口（gm.item.peer.host），无法生成可确认的预览", null);
        }
        UserItemPreviewView view = previews.preview(userId, reason, items);
        if (UserItemPreviewView.OUTCOME_UNAVAILABLE.equals(view.outcome())) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_REJECTED,
                    "用户所有者暂时无法生成物品预览："
                            + (view.message() == null || view.message().isBlank()
                            ? view.resultCode() : view.message()), null);
        }
        if (!UserItemPreviewView.OUTCOME_OK.equals(view.outcome())) {
            if (!UserItemPreviewView.OUTCOME_REJECTED.equals(view.outcome())) {
                throw new UserItemUnavailableException(UserItemUnavailableException.REASON_PEER_FAILED,
                        "用户所有者返回了未知预览结论：" + view.outcome(), null);
            }
            // 所有者明确业务拒绝：展示原因，但不生成可确认的命令。
            return new GmItemPreview(null, false, view.outcome(), view.resultCode(), view.message(),
                    view, "", "", nowMs, 0L);
        }
        String context = previewContextOf(view);
        long expiresAtMs;
        try {
            expiresAtMs = Math.addExact(nowMs, GmItemCommand.PREVIEW_TTL_MS);
        } catch (ArithmeticException e) {
            throw new IllegalStateException("预览过期时刻溢出：nowMs=" + nowMs, e);
        }
        String previewDigest = GmItemPreviewDigest.of(payloadDigest, context, expiresAtMs, view);
        String previewResult = GmItemPreviewText.of(view);
        GmItemCommand draft = GmItemCommand.preview(commandId, operator, userId, reason, items,
                view.deliveryPath(), previewDigest, previewResult, context, expiresAtMs, nowMs);
        store.insert(draft);
        return new GmItemPreview(commandId, true, view.outcome(), view.resultCode(), view.message(),
                view, previewDigest, context, nowMs, expiresAtMs);
    }

    /** Validate user intent before a controller applies scope policy or makes an owner RPC. */
    public void validatePreviewRequest(String operator, long userId, String reason,
                                       List<GmItemCommand.Row> items) {
        GmItemCommand.accepted("preview-validation", operator, userId, reason, items, clockMs.getAsLong());
    }

    /**
     * 确认一条待确认预览并尝试派发（<b>二次确认</b>）。
     *
     * <p>条件更新绑定 {@code commandId + PREVIEW + PreviewDigest + 未过期}；确认成功才进入
     * {@code ACCEPTED}；二次确认不代表独立双人审批。确认成功后同步尝试派发。
     *
     * @param operator      确认人（认证会话产生；范围校验在控制器按命令的 userId/items 执行）
     * @param commandId     预览返回的命令 id
     * @param previewDigest 预览返回的摘要（原样回传）
     * @return 确认并尝试派发后的命令视图
     * @throws IllegalArgumentException 命令不存在或摘要形态非法
     * @throws GmApprovalException      摘要不符 / 已过期 / 状态冲突
     */
    public GmItemCommand confirm(String operator, String commandId, String previewDigest) {
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("操作员不能为空");
        }
        if (previewDigest == null || !previewDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("previewDigest 必须是 64 位小写十六进制（sha256）：" + previewDigest);
        }
        GmItemCommand command = require(commandId);
        if (command.status() != GmItemCommandStatus.PREVIEW) {
            // 终态、已确认/在途/未知都只返回当前结果：重复确认不触发新的资产副作用。
            return command;
        }
        long nowMs = clockMs.getAsLong();
        if (command.previewExpiresAtMs() == null || nowMs > command.previewExpiresAtMs()) {
            store.expirePreview(commandId, nowMs);
            throw new GmApprovalException("PREVIEW_EXPIRED",
                    "命令 " + commandId + " 的预览已过期（有效期至 " + command.previewExpiresAtMs()
                            + "）：本次未执行，请重新预览");
        }
        if (!Objects.equals(command.previewDigest(), previewDigest)) {
            throw new GmApprovalException("PREVIEW_DIGEST_MISMATCH",
                    "预览摘要与命令 " + commandId + " 记录的不一致：请重新预览，不能确认过期的预览内容");
        }
        boolean confirmed = store.confirmPreview(commandId, previewDigest, nowMs);
        if (!confirmed) {
            GmItemCommand current = require(commandId);
            if (current.status() != GmItemCommandStatus.PREVIEW) {
                return current;
            }
            throw new GmApprovalException("PREVIEW_CONFIRM_CONFLICT",
                    "命令 " + commandId + " 的确认未生效（已被别人确认或状态已变化），请刷新后查看当前状态");
        }
        return dispatch(commandId);
    }

    /**
     * 推进一条已受理的命令（也是「重试」的唯一入口）。
     *
     * <p>终态命令直接返回，不重发；{@code PROCESSING} 且租约未过期时也不重发 ——
     * 那时返回的是「别人正在推进」，而不是一次新的副作用。
     *
     * @param commandId 命令身份（必须是库里已有的那条）
     * @return 推进后的命令视图
     * @throws IllegalArgumentException 库里没有这条命令
     */
    public GmItemCommand dispatch(String commandId) {
        GmItemCommand command = require(commandId);
        if (command.isFinal()) {
            return command;
        }
        if (command.status() == GmItemCommandStatus.PREVIEW) {
            long nowMs = clockMs.getAsLong();
            if (command.previewExpiresAtMs() != null && nowMs > command.previewExpiresAtMs()) {
                store.expirePreview(commandId, nowMs);
                throw new GmApprovalException("PREVIEW_EXPIRED",
                        "命令 " + commandId + " 的预览已过期（有效期至 " + command.previewExpiresAtMs()
                                + "）：本次未执行，请重新预览");
            }
            throw new GmApprovalException("PREVIEW_REQUIRED",
                    "命令 " + commandId + " 尚未二次确认：请先确认预览，不能直接派发");
        }
        requireApprovedForDispatch(command);
        long nowMs = clockMs.getAsLong();
        if (!store.claimForDispatch(commandId, nowMs, leaseMs)) {
            // 别人已经领走（PROCESSING 未过期）或刚刚定案：返回当前事实，不派发第二次。
            return require(commandId);
        }
        GmItemGrantView view;
        try {
            view = client.grant(command.commandId(), command.userId(), command.reason(),
                    command.operator(), command.items(), confirmationFor(command));
        } catch (UserItemUnavailableException e) {
            Long before = revisionBeforeOf(command);
            if (UserItemUnavailableException.REASON_UNREACHABLE.equals(e.reason())
                    || UserItemUnavailableException.REASON_PEER_FAILED.equals(e.reason())) {
                // 没拿到应答 / 对端执行时抛了异常：请求可能已经到达并提交。
                // 记未定案，等按原身份再查 —— 说成「没执行」会让调用方换 id 重发。
                store.finish(commandId, GmItemCommandStatus.UNKNOWN, e.reason(), e.getMessage(),
                        before, null, clockMs.getAsLong());
            } else {
                // NOT_CONFIGURED / REJECTED / STORE_NOT_CONFIGURED：都发生在业务之前，确定没执行。
                store.finish(commandId, GmItemCommandStatus.REJECTED, e.reason(), e.getMessage(),
                        before, null, clockMs.getAsLong());
            }
            return require(commandId);
        }
        applyOutcome(command, view);
        return require(commandId);
    }

    /** 读一条命令（页面按 id 查结果）。 */
    public Optional<GmItemCommand> find(String commandId) {
        return store.find(commandId);
    }

    /**
     * 取尚未定案的命令（启动恢复与「有没有卡住的命令」都读它）。
     *
     * <p>只读：<b>不自动派发</b>。自动重放会替运维做「这笔奖励到底该不该发」的判断，
     * 而 {@code UNKNOWN} 的那些恰恰需要人工先查权威结果。
     */
    public List<GmItemCommand> findUnfinished(int limit) {
        return store.findUnfinished(limit);
    }

    private void applyOutcome(GmItemCommand command, GmItemGrantView view) {
        String commandId = command.commandId();
        long nowMs = clockMs.getAsLong();
        Long before = revisionBeforeOf(command);
        if (GmItemGrantView.OUTCOME_COMMITTED.equals(view.outcome())) {
            Long after = view.revision() > 0 ? Long.valueOf(view.revision()) : null;
            store.finish(commandId, GmItemCommandStatus.COMMITTED, view.resultCode(), view.message(),
                    before, after, nowMs);
            return;
        }
        if (GmItemGrantView.OUTCOME_REJECTED.equals(view.outcome())) {
            store.finish(commandId, GmItemCommandStatus.REJECTED, view.resultCode(), view.message(),
                    before, null, nowMs);
            return;
        }
        if (GmItemGrantView.OUTCOME_UNKNOWN.equals(view.outcome())) {
            store.finish(commandId, GmItemCommandStatus.UNKNOWN, view.resultCode(), view.message(),
                    before, null, nowMs);
            return;
        }
        // 对端回了本端不认识的定案状态：既不能当成功（资产可能没到），也不能当拒绝
        // （可能已经执行）。按未定案处理，并把人读原文带上。
        store.finish(commandId, GmItemCommandStatus.UNKNOWN, "UNRECOGNIZED_OUTCOME",
                "对端回了未知的 outcome「" + view.outcome() + "」：" + view.message(), before, null, nowMs);
    }

    /** 从预览上下文（{@code path|instance|revision|digest}）提取预览时缓存修订号。 */
    private static Long revisionBeforeOf(GmItemCommand command) {
        String context = command.previewContext();
        if (context == null) {
            return null;
        }
        String[] parts = context.split("\\|", -1);
        if (parts.length != 4) {
            return null;
        }
        try {
            long revision = Long.parseLong(parts[2]);
            return revision > 0 ? Long.valueOf(revision) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * 派发时带回的预览确认上下文：优先用审批行冻结的预览，其次用命令确认时固定的预览。
     *
     * <p>{@code checkFreshness} 只在<b>首次</b>派发时为真（{@code attemptCount == 0}）：
     * 重试时对端可能已经执行过，再按修订号复核只会因为「自己上次的写入」而误判过期。
     * 即便如此，投递路径仍必须原样携带，防止在线状态变化把库存命令改写成邮件（或反过来）。
     */
    private com.zyd.game.rpc.useritem.ItemGrantConfirmation confirmationFor(GmItemCommand command) {
        GmItemApproval latest = approvalStore.findLatest(command.commandId()).orElse(null);
        if (latest != null && latest.allowsDispatch() && latest.preview() != null) {
            GmItemApproval.Preview preview = latest.preview();
            return new com.zyd.game.rpc.useritem.ItemGrantConfirmation(preview.deliveryPath(),
                    preview.cacheInstanceId(), preview.cacheRevision(), preview.definitionDigest(),
                    command.attemptCount() == 0);
        }
        if (command.deliveryPath() != null && command.previewContext() != null) {
            return confirmationFromContext(command.deliveryPath(), command.previewContext(),
                    command.attemptCount() == 0);
        }
        return null;
    }

    /** 预览上下文（{@code path|instance|revision|digest}）→ 发放确认上下文。 */
    private static com.zyd.game.rpc.useritem.ItemGrantConfirmation confirmationFromContext(
            String deliveryPath, String previewContext, boolean checkFreshness) {
        String[] parts = previewContext.split("\\|", -1);
        if (parts.length != 4 || !deliveryPath.equals(parts[0])) {
            throw new IllegalStateException("命令的预览上下文损坏（需要 path|instance|revision|digest）："
                    + previewContext);
        }
        long revision;
        try {
            revision = Long.parseLong(parts[2]);
        } catch (NumberFormatException e) {
            throw new IllegalStateException("命令的预览上下文修订号不是数字：" + previewContext, e);
        }
        return new com.zyd.game.rpc.useritem.ItemGrantConfirmation(parts[0], parts[1], revision,
                parts[3], checkFreshness);
    }

    /** 预览上下文文本；字段里含分隔符视为对端协议异常（不能拼出有歧义的上下文）。 */
    private static String previewContextOf(UserItemPreviewView view) {
        String path = view.deliveryPath();
        if (!com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_INVENTORY.equals(path)
                && !com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_MAIL.equals(path)) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_PEER_FAILED,
                    "预览应答的投递路径非法：" + path, null);
        }
        String instance = view.cacheInstanceId() == null ? "" : view.cacheInstanceId();
        String digest = view.definitionDigest() == null ? "" : view.definitionDigest();
        if (instance.indexOf('|') >= 0 || digest.indexOf('|') >= 0) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_PEER_FAILED,
                    "预览应答的所有者上下文含有非法分隔符", null);
        }
        if (com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_INVENTORY.equals(path) && digest.isBlank()) {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_PEER_FAILED,
                    "在线预览缺少定义摘要：不能生成可确认的预览", null);
        }
        return path + '|' + instance + '|' + view.cacheRevision() + '|' + digest;
    }

    private GmItemCommand require(String commandId) {
        if (commandId == null || commandId.isBlank()) {
            throw new IllegalArgumentException("commandId 不能为空");
        }
        return store.find(commandId).orElseThrow(() -> new IllegalArgumentException(
                "没有这条命令：「" + commandId + "」（命令身份由受理时生成，不能凭空重试）"));
    }

    /**
     * 派发门禁：需要审批的命令必须有「已批准且载荷未变」的证据。
     *
     * <p>三种情形：
     * <ul>
     *   <li>没有任何审批行：受理时判定器认为不需要审批，放行；</li>
     *   <li>最新是 {@code PENDING}：拒绝（还有人在等第二个人）；</li>
     *   <li>最新是最终决定：只有 {@code APPROVED} 且
     *       {@code approval.payloadDigest == command.payloadDigest} 才放行。</li>
     * </ul>
     *
     * <p><b>为什么必须比对摘要</b>：审批冻结的是「当时的载荷」。只查「有没有批准行」，
     * 批准之后把数量改大再派发就能绕过双人控制 —— 摘要一致才证明批准的就是现在要发的。
     *
     * <p>被否决 / 作废的命令不在这里报错，而是由审批动作把它写成终态；
     * 若库里出现「未定案但审批不是批准」的行，同样拒绝（失败方向是「卡住、需要人看」）。
     */
    private void requireApprovedForDispatch(GmItemCommand command) {
        var latest = approvalStore.findLatest(command.commandId());
        if (latest.isEmpty()) {
            return;
        }
        GmItemApproval approval = latest.get();
        if (approval.decision() == GmItemApproval.Decision.PENDING) {
            throw new GmApprovalException("APPROVAL_PENDING",
                    "命令 " + command.commandId() + " 正在等待第二人审批，不派发");
        }
        if (!approval.allowsDispatch()) {
            throw new GmApprovalException("APPROVAL_" + approval.decision().name(),
                    "命令 " + command.commandId() + " 的审批结论是 " + approval.decision() + "，不派发");
        }
        if (!approval.payloadDigest().equals(command.payloadDigest())) {
            throw new GmApprovalException(GmApprovalException.REASON_DIGEST_MISMATCH,
                    "审批的载荷摘要与命令当前摘要不一致（审批后被改过）：批准 "
                            + approval.payloadDigest() + "，当前 " + command.payloadDigest());
        }
    }
}
