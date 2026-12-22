package com.zyd.game.gm.user;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/**
 * <b>一条 GM 物品发放命令的完整视图</b>：授权时的意图 + 当前状态 + 结果。
 *
 * <p>对应 {@code game-platform/db/schema/13-platform_gm.schema.sql} 的 {@code gm_item_command}。
 * <b>它是「GM 侧证据」，不是玩家库存</b>：库存的权威在游戏服的 {@code user_item}，
 * 两者不一致时以游戏服为准（本类只记录 GM 推进到哪一步）。
 *
 * <h2>为什么存完整意图而不是只存摘要</h2>
 * 摘要只能证明「收到过一条内容相同的命令」，重启后无法重建「要发什么」。恢复一个
 * 已受理但未派发的命令，靠的正是 {@link #items()} 这份完整载荷（设计文档 §3.1）。
 *
 * <h2>摘要与顺序无关</h2>
 * {@link #digestOf} 先把物品行按「种类 + 定义 id」排序再拼接：调用方把两行换个书写顺序
 * 不该被当成「同键不同内容」。这一点与游戏服 {@code ItemCommandDigests} 同一口径 ——
 * 两边对「同一条命令」的判定必须一致，否则 GM 认为能重试、游戏服却报冲突。
 *
 * @param commandId    命令身份（{@code [A-Za-z0-9._:-]{1,64}}，受理时生成一次，重试复用）
 * @param operator     发起并批准的操作员登录名
 * @param userId       目标用户
 * @param reason       变更原因（{@code ItemChangeReason} 的常量）
 * @param items        完整意图（至少一项）
 * @param payloadDigest 意图摘要（sha256 hex，见 {@link #digestOf}）
 * @param status       推进状态
 * @param resultCode   业务结论码；未定案时为 {@code null}
 * @param resultDetail 人读说明；可为 {@code null}
 * @param attemptCount 已派发次数
 * @param createdAtMs  受理时刻（写意图那一刻）
 * @param updatedAtMs  最后一次状态变化时刻
 * @param deliveryPath 预览确认时固定的投递路径（{@code INVENTORY} / {@code MAIL}）；旧命令为 {@code null}
 * @param previewDigest 预览摘要（sha256 hex）；旧命令为 {@code null}
 * @param previewResult 预览结果摘要文本（展示用，不参与判重）；旧命令为 {@code null}
 * @param previewContext 预览时固定的所有者上下文（{@code path|instance|revision|digest}）；旧命令为 {@code null}
 * @param previewExpiresAtMs 预览过期时刻；旧命令为 {@code null}
 * @param confirmedAtMs 二次确认时刻；未确认为 {@code null}
 * @param revisionBefore 预览时所有者缓存修订号（来自 previewContext）；旧命令/未取到为 {@code null}
 * @param revisionAfter 派发成功后所有者缓存修订号（来自发放应答）；离線/拒绝/未定案为 {@code null}
 */
public record GmItemCommand(String commandId, String operator, long userId, String reason, List<Row> items,
                            String payloadDigest, GmItemCommandStatus status, String resultCode,
                            String resultDetail, int attemptCount, long createdAtMs, long updatedAtMs,
                            String deliveryPath, String previewDigest, String previewResult,
                            String previewContext, Long previewExpiresAtMs, Long confirmedAtMs,
                            Long revisionBefore, Long revisionAfter) {

    /** 一次发放的单项上限：与协议层 {@code ItemGrantRequest.MAX_ITEMS} 同一口径。 */
    public static final int MAX_ITEMS = 100;

    /** {@code commandId} 的字符上限：与游戏服的形态校验同一口径。 */
    public static final int MAX_COMMAND_ID_LENGTH = 64;

    /** {@code reason} 的 UTF-8 字节上限：与协议层同一口径。 */
    public static final int MAX_REASON_BYTES = 32;

    /** {@code operator} 的 UTF-8 字节上限：与协议层同一口径。 */
    public static final int MAX_OPERATOR_BYTES = 64;

    /** 物品种类名的 UTF-8 字节上限（{@code currency} / {@code prop}）。 */
    public static final int MAX_TYPE_BYTES = 16;

    /** 结果说明的字符上限（与 DDL 的 {@code VARCHAR(512)} 对齐）。 */
    public static final int MAX_RESULT_DETAIL_CHARS = 512;

    /** 预览结果说明文本的字符上限（DDL 用 TEXT）。 */
    public static final int MAX_PREVIEW_RESULT_CHARS = 8000;

    /** 预览有效期：默认 5 分钟。 */
    public static final long PREVIEW_TTL_MS = 300_000L;

    /** 旧构造（无预览确认字段）：旧流程 / 历史行兼容。 */
    public GmItemCommand(String commandId, String operator, long userId, String reason, List<Row> items,
                         String payloadDigest, GmItemCommandStatus status, String resultCode,
                         String resultDetail, int attemptCount, long createdAtMs, long updatedAtMs) {
        this(commandId, operator, userId, reason, items, payloadDigest, status, resultCode, resultDetail,
                attemptCount, createdAtMs, updatedAtMs, null, null, null, null, null, null, null, null);
    }

    /** 兼容旧构造（无前后修订字段）。 */
    public GmItemCommand(String commandId, String operator, long userId, String reason, List<Row> items,
                         String payloadDigest, GmItemCommandStatus status, String resultCode,
                         String resultDetail, int attemptCount, long createdAtMs, long updatedAtMs,
                         String deliveryPath, String previewDigest, String previewResult,
                         String previewContext, Long previewExpiresAtMs, Long confirmedAtMs) {
        this(commandId, operator, userId, reason, items, payloadDigest, status, resultCode, resultDetail,
                attemptCount, createdAtMs, updatedAtMs, deliveryPath, previewDigest, previewResult,
                previewContext, previewExpiresAtMs, confirmedAtMs, null, null);
    }

    public GmItemCommand {
        requireCommandId(commandId);
        if (operator == null || operator.isBlank()) {
            throw new IllegalArgumentException("operator 不能为空：没有操作员的发放无法追责");
        }
        if (utf8Length(operator) > MAX_OPERATOR_BYTES) {
            throw new IllegalArgumentException("operator 的 UTF-8 字节数超上限：" + utf8Length(operator)
                    + " > " + MAX_OPERATOR_BYTES);
        }
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        if (reason == null || reason.isBlank()) {
            throw new IllegalArgumentException("reason 不能为空：变更原因要进审计");
        }
        if (utf8Length(reason) > MAX_REASON_BYTES) {
            throw new IllegalArgumentException("reason 的 UTF-8 字节数超上限：" + utf8Length(reason)
                    + " > " + MAX_REASON_BYTES);
        }
        items = validateItems(items);
        if (payloadDigest == null || !payloadDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("payloadDigest 必须是 64 位小写十六进制（sha256）：" + payloadDigest);
        }
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        if (attemptCount < 0) {
            throw new IllegalArgumentException("attemptCount 不能为负：" + attemptCount);
        }
        if (createdAtMs <= 0) {
            throw new IllegalArgumentException("createdAtMs 必须为正：" + createdAtMs);
        }
        if (updatedAtMs < createdAtMs) {
            throw new IllegalArgumentException("updatedAtMs 早于 createdAtMs：" + updatedAtMs + " < " + createdAtMs);
        }
        if (resultDetail != null && resultDetail.length() > MAX_RESULT_DETAIL_CHARS) {
            // 超长说明有人把整批载荷写进了说明；在入口截断，别让库以「数据过长」失败。
            resultDetail = resultDetail.substring(0, MAX_RESULT_DETAIL_CHARS);
        }
        if (deliveryPath != null
                && !com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_INVENTORY.equals(deliveryPath)
                && !com.zyd.game.rpc.useritem.ItemGrantRequest.PATH_MAIL.equals(deliveryPath)) {
            throw new IllegalArgumentException("deliveryPath 只能是 INVENTORY / MAIL：" + deliveryPath);
        }
        if (previewDigest != null && !previewDigest.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("previewDigest 必须是 64 位小写十六进制（sha256）：" + previewDigest);
        }
        if (previewResult != null && previewResult.length() > MAX_PREVIEW_RESULT_CHARS) {
            previewResult = previewResult.substring(0, MAX_PREVIEW_RESULT_CHARS);
        }
        if (previewContext != null) {
            String[] parts = previewContext.split("\\|", -1);
            if (parts.length != 4) {
                throw new IllegalArgumentException("previewContext 需要 4 段（path|instance|revision|digest）："
                        + previewContext);
            }
            if (deliveryPath != null && !deliveryPath.equals(parts[0])) {
                throw new IllegalArgumentException("previewContext 的路径与 deliveryPath 不一致：" + previewContext);
            }
            try {
                if (Long.parseLong(parts[2]) < 0) {
                    throw new IllegalArgumentException("previewContext 的修订号不能为负：" + previewContext);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("previewContext 的修订号不是数字：" + previewContext, e);
            }
        }
        if (previewExpiresAtMs != null && previewExpiresAtMs <= 0) {
            throw new IllegalArgumentException("previewExpiresAtMs 必须为正：" + previewExpiresAtMs);
        }
        if (confirmedAtMs != null && confirmedAtMs < createdAtMs) {
            throw new IllegalArgumentException("confirmedAtMs 早于 createdAtMs：" + confirmedAtMs + " < "
                    + createdAtMs);
        }
        if (revisionBefore != null && revisionBefore < 0) {
            throw new IllegalArgumentException("revisionBefore 不能为负：" + revisionBefore);
        }
        if (revisionAfter != null && revisionAfter < 0) {
            throw new IllegalArgumentException("revisionAfter 不能为负：" + revisionAfter);
        }
        if (status == GmItemCommandStatus.PREVIEW) {
            if (deliveryPath == null || previewDigest == null || previewResult == null
                    || previewContext == null || previewExpiresAtMs == null) {
                throw new IllegalArgumentException("PREVIEW 状态必须带完整预览字段（deliveryPath / "
                        + "previewDigest / previewResult / previewContext / previewExpiresAtMs）");
            }
            if (previewExpiresAtMs <= createdAtMs) {
                throw new IllegalArgumentException("预览过期时刻必须晚于创建时刻：" + previewExpiresAtMs
                        + " <= " + createdAtMs);
            }
            if (confirmedAtMs != null) {
                throw new IllegalArgumentException("PREVIEW 状态不能已有确认时刻：" + confirmedAtMs);
            }
        }
    }

    /**
     * 组装一条刚完成预览、等待二次确认的命令（状态 {@link GmItemCommandStatus#PREVIEW}）。
     *
     * @param commandId          命令 id（由 {@link GmItemGrantService} 生成一次）
     * @param operator           发起操作员
     * @param userId             目标用户
     * @param reason             变更原因
     * @param items              完整意图
     * @param deliveryPath       预览固定的投递路径
     * @param previewDigest      预览摘要
     * @param previewResult      预览结果文本
     * @param previewContext     预览时的所有者上下文
     * @param previewExpiresAtMs 预览过期时刻
     * @param nowMs              创建时刻
     */
    public static GmItemCommand preview(String commandId, String operator, long userId, String reason,
                                        List<Row> items, String deliveryPath, String previewDigest,
                                        String previewResult, String previewContext, long previewExpiresAtMs,
                                        long nowMs) {
        return new GmItemCommand(commandId, operator, userId, reason, items,
                digestOf(userId, reason, items), GmItemCommandStatus.PREVIEW, null, null, 0, nowMs, nowMs,
                deliveryPath, previewDigest, previewResult, previewContext, previewExpiresAtMs, null,
                null, null);
    }

    /** 是否已定案（不再迁移）。 */
    public boolean isFinal() {
        return status.isFinal();
    }

    /**
     * 组装一条刚受理（尚未派发）的命令。
     *
     * @param commandId 命令身份（由 {@link GmItemGrantService} 生成一次）
     * @param operator  操作员
     * @param userId    目标用户
     * @param reason    变更原因
     * @param items     完整意图
     * @param nowMs     受理时刻
     * @return 状态为 {@link GmItemCommandStatus#ACCEPTED} 的命令
     */
    public static GmItemCommand accepted(String commandId, String operator, long userId, String reason,
                                         List<Row> items, long nowMs) {
        return new GmItemCommand(commandId, operator, userId, reason, items,
                digestOf(userId, reason, items), GmItemCommandStatus.ACCEPTED,
                null, null, 0, nowMs, nowMs);
    }

    /**
     * 意图摘要：{@code userId|reason|排序后的 type:defineId:amount 列表} 的 sha256。
     *
     * <p><b>为什么把 userId 与 reason 也算进去</b>：只摘要物品行的话，「同一条命令改成发给
     * 另一个玩家」会被判成同一笔 —— 而那是完全不同的一件事。
     *
     * <p><b>为什么排序</b>：书写顺序不是内容。两个操作员按不同顺序录入同一批物品，
     * 应该被认成同一条命令（重试可复用），而不是「同键不同内容」的冲突。
     */
    public static String digestOf(long userId, String reason, List<Row> items) {
        List<Row> sorted = validateItems(items);
        List<String> parts = new ArrayList<>(sorted.size());
        for (Row row : sorted) {
            parts.add(row.type() + ':' + row.defineId() + ':' + row.amount());
        }
        parts.sort(String::compareTo);
        String canonical = userId + "|" + reason + "|" + String.join(",", parts);
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            // 每个 JDK 都必须有 SHA-256；没有说明运行时被裁剪过，继续跑只会得到不可比的摘要。
            throw new IllegalStateException("运行时缺少 SHA-256（java.security.MessageDigest）", e);
        }
    }

    private static List<Row> validateItems(List<Row> items) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("一次发放至少要有一项物品（空命令只会白走一趟校验）");
        }
        if (items.size() > MAX_ITEMS) {
            throw new IllegalArgumentException("发放项数 " + items.size() + " 超过上限 " + MAX_ITEMS);
        }
        List<Row> sorted = new ArrayList<>(items.size());
        for (Row row : items) {
            if (row == null) {
                throw new IllegalArgumentException("发放项里有 null");
            }
            sorted.add(row);
        }
        sorted.sort((a, b) -> {
            int byType = a.type().compareTo(b.type());
            return byType != 0 ? byType : Integer.compare(a.defineId(), b.defineId());
        });
        // 规范化：同一「种类 + 定义」的多行合并成一行（设计文档 §2 要求「规范化的完整物品变更」）。
        // 不合并的话，录入成两行 5 与一行 10 会得到两个摘要 —— 明明是同一批东西，
        // 却被判成「同键不同内容」。游戏服侧同样按用户+物品合并，两边口径必须一致。
        List<Row> merged = new ArrayList<>(sorted.size());
        for (Row row : sorted) {
            Row last = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (last != null && last.type().equals(row.type()) && last.defineId() == row.defineId()) {
                long sum;
                try {
                    sum = Math.addExact(last.amount(), row.amount());
                } catch (ArithmeticException e) {
                    throw new IllegalArgumentException("同一物品的数量合并后溢出：" + last.type() + ':'
                            + last.defineId(), e);
                }
                merged.set(merged.size() - 1, new Row(last.type(), last.defineId(), sum));
            } else {
                merged.add(row);
            }
        }
        return List.copyOf(merged);
    }

    private static void requireCommandId(String commandId) {
        if (commandId == null || !commandId.matches("[A-Za-z0-9._:-]{1," + MAX_COMMAND_ID_LENGTH + '}')) {
            throw new IllegalArgumentException("commandId 形态非法（需要 [A-Za-z0-9._:-]{1," + MAX_COMMAND_ID_LENGTH
                    + "}）：" + commandId);
        }
    }

    private static int utf8Length(String value) {
        return value.getBytes(StandardCharsets.UTF_8).length;
    }

    /**
     * 一项发放。
     *
     * @param type     物品种类名（{@code ItemType.storageName()} 的小写形式）
     * @param defineId 定义 id
     * @param amount   数量（必须为正；扣减是另一条命令）
     */
    public record Row(String type, int defineId, long amount) {

        public Row {
            if (type == null || type.isBlank()) {
                throw new IllegalArgumentException("物品类型不能为空");
            }
            if (!type.matches("[a-z][a-z0-9_]{0," + (MAX_TYPE_BYTES - 1) + '}')) {
                // 种类名会进线格式、SQL 与意图文本（: 与 ; 是分隔符）；放开字符集就得同时
                // 引入转义，那比「只允许一种形态」脆弱得多。
                throw new IllegalArgumentException("物品类型形态非法（需要 [a-z][a-z0-9_]*，"
                        + "与 ItemType.storageName 一致）：" + type);
            }
            if (defineId <= 0) {
                throw new IllegalArgumentException("defineId 必须为正：" + defineId);
            }
            if (amount <= 0) {
                throw new IllegalArgumentException("发放数量必须为正（扣减走另一条命令）：" + amount);
            }
        }
    }
}
