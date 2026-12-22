package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.zyd.game.misc.item.Item;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>一次物品变更</b>：给某个用户的一批物品增减，带原因、变更集 id 与状态机。
 *
 * <h2>状态机为什么必须存在</h2>
 * 参考实现把「校验」与「执行」拆成两步，中间如果调用方又改了这批物品，
 * 校验就白做了。这里用 {@code NEW → VALIDATED → FINISHED} 单向状态：
 * <ul>
 *   <li>执行前必须是 {@code VALIDATED}（挡住「跳过校验直接写」）；</li>
 *   <li>只能 {@code finish} 一次（挡住「同一批执行两遍」）；</li>
 *   <li>校验后不允许再追加物品（{@link #items()} 返回不可变副本）。</li>
 * </ul>
 *
 * <h2>为什么同一批里要合并同一物品</h2>
 * 一次奖励里写了两次同一个道具是常见配置。如果不合并，各自看都没超上限，
 * 合起来就超了 —— 那正是「上限看起来生效、实际被绕过」的形态。
 * 合并用 {@link Math#addExact}，溢出抛异常而不是变成负数。
 *
 * <h2>并发</h2>
 * <b>本类不是线程安全的</b>：一次变更必须在该用户的串行上下文里使用。
 */
public final class ItemChangeContext {

    /** 变更阶段。 */
    public enum State {
        /** 刚构造，还没校验。 */
        NEW,
        /** 已全部校验通过，可以执行。 */
        VALIDATED,
        /** 已执行完成，不能再执行。 */
        FINISHED
    }

    private final long userId;

    private final String reason;

    private final String changeSetId;

    /** 操作员标识（GM 认证会话产生）；非 GM 来源可为空串。用于负余额/追缴命令的可解释证据。 */
    private final String operator;

    private final List<Item> items;

    private State state = State.NEW;

    /** 本次执行是否是「命中历史命令、直接返回原结果」。 */
    private boolean replayed;

    /**
     * 命令身份（{@code changeSetId}）的合法形态：1~64 个 {@code [A-Za-z0-9._:-]}。
     *
     * <p>为什么要在服务端再校验一遍：这个值由上游（GM 请求）生成并携带，
     * 服务端拿到的只是一个字符串。不校验就会有两类问题：
     * <ul>
     *   <li>空串 / 空白 → 退化成「没有身份」，判重永远查不到记录，重试就重复发放；</li>
     *   <li>超长或带控制字符 → 超出主键长度或把日志行拆断（排查时看不到原始值）。</li>
     * </ul>
     * 允许的字符集覆盖 UUID、ULID、业务单号与 {@code 环境:用户:单号} 这类复合形态。
     */
    private static final java.util.regex.Pattern CHANGE_SET_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private ItemChangeContext(long userId, String reason, String changeSetId, List<Item> items,
                              String operator) {
        if (userId <= 0) {
            throw new IllegalArgumentException("userId 必须为正：" + userId);
        }
        this.userId = userId;
        this.reason = ItemChangeReason.requireValid(reason);
        this.changeSetId = requireChangeSetId(changeSetId);
        this.operator = operator == null ? "" : operator;
        if (this.operator.length() > 64) {
            throw new IllegalArgumentException("operator 过长（最多 64 字符）：" + this.operator.length());
        }
        this.items = List.copyOf(items);
        if (this.items.isEmpty()) {
            throw new IllegalArgumentException("一次变更至少要有一件物品（空变更只会白走一趟校验）");
        }
    }

    private static String requireChangeSetId(String changeSetId) {
        if (changeSetId == null || changeSetId.isBlank()) {
            throw new IllegalArgumentException("changeSetId 必须由调用方给出：服务端不生成命令身份 —— "
                    + "自动生成会让「上游重试」变成一条新命令，判重失效、重复发放");
        }
        if (!CHANGE_SET_ID.matcher(changeSetId).matches()) {
            throw new IllegalArgumentException("changeSetId 只允许 1~64 个 [A-Za-z0-9._:-]："
                    + changeSetId.length() + " 个字符「" + changeSetId + "」");
        }
        return changeSetId;
    }

    /**
     * 构造一次变更，<b>自动生成</b>变更集 id。
     *
     * <p><b>只用于演算与用例</b>：服务端写入口必须用
     * {@link #of(long, String, String, List)} 并显式带上上游给的 {@code changeSetId}。
     * 生产路径用这个工厂就等于「每次重试都是新命令」—— 判重永远查不到记录，
     * 重复发放不会报错，只会多发。
     *
     * @param userId 目标用户
     * @param reason 变更原因（见 {@link ItemChangeReason}）
     * @param items  物品（至少一件）
     */
    public static ItemChangeContext ofGenerated(long userId, String reason, List<Item> items) {
        return new ItemChangeContext(userId, reason, UUID.randomUUID().toString(), items, "");
    }

    /**
     * 构造一次变更，显式指定变更集 id（<b>服务端写入口的唯一入口</b>）。
     *
     * <p>上游（GM 请求）生成并随请求携带；服务端只做形态校验与判重，不生成、不改写。
     * 重试必须复用同一个值 —— 那正是判重的依据。
     *
     * @param changeSetId 命令身份，1~64 个 {@code [A-Za-z0-9._:-]}，不可为空
     */
    public static ItemChangeContext of(long userId, String reason, String changeSetId, List<Item> items) {
        return new ItemChangeContext(userId, reason, changeSetId, items, "");
    }

    /**
     * 构造一次带操作员身份的变更（GM/受信任入口使用）。
     *
     * @param operator 操作员标识；{@code null} 归一为空串。{@code RECLAIM} 命令必须非空
     */
    public static ItemChangeContext of(long userId, String reason, String changeSetId, List<Item> items,
                                       String operator) {
        return new ItemChangeContext(userId, reason, changeSetId, items, operator);
    }

    public long userId() {
        return userId;
    }

    public String reason() {
        return reason;
    }

    public String changeSetId() {
        return changeSetId;
    }

    /** 操作员标识；非 GM 来源为空串。 */
    public String operator() {
        return operator;
    }

    /** 原始物品（不可变）。 */
    public List<Item> items() {
        return items;
    }

    public State state() {
        return state;
    }

    /**
     * <b>按「类型 + 定义 id」合并后的物品</b>：校验与执行都用这一份。
     *
     * @throws ArithmeticException 同一物品的累计数量溢出 {@code long}
     */
    public List<Item> mergedItems() {
        Map<ItemType, Map<Integer, Long>> merged = new LinkedHashMap<>();
        for (Item item : items) {
            Map<Integer, Long> byId = merged.computeIfAbsent(item.type(), t -> new LinkedHashMap<>());
            long total = Math.addExact(byId.getOrDefault(item.defineId(), 0L), item.amount());
            byId.put(item.defineId(), total);
        }
        List<Item> result = new ArrayList<>();
        for (Map.Entry<ItemType, Map<Integer, Long>> byType : merged.entrySet()) {
            for (Map.Entry<Integer, Long> byId : byType.getValue().entrySet()) {
                result.add(Item.of(byType.getKey(), byId.getKey(), byId.getValue()));
            }
        }
        return result;
    }

    /** 供 {@code UserItemService} 校验前调用。 */
    void checkBeforeValidate() {
        if (state != State.NEW) {
            throw new IllegalStateException("这次变更已经" + describe(state) + "，不能再次校验：changeSetId="
                    + changeSetId);
        }
    }

    /** 供 {@code UserItemService} 校验通过后调用。 */
    void setValidated() {
        if (state != State.NEW) {
            throw new IllegalStateException("状态机只能 NEW → VALIDATED：当前 " + state);
        }
        state = State.VALIDATED;
    }

    /** 供 {@code UserItemService} 执行前调用。 */
    void checkBeforeExecute() {
        if (state != State.VALIDATED) {
            throw new IllegalStateException("执行前必须先校验通过（当前 " + describe(state)
                    + "）：跳过校验直接写会让「上限 / 不足」失效，changeSetId=" + changeSetId);
        }
    }

    /** 供 {@code UserItemService} 执行完成后调用。 */
    void setFinished() {
        if (state != State.VALIDATED) {
            throw new IllegalStateException("只能 VALIDATED → FINISHED：当前 " + state);
        }
        state = State.FINISHED;
    }

    /**
     * 供 {@code UserItemService} 命中历史命令、直接返回原结果时调用。
     *
     * <p>重放不再用<b>当前</b>定义和余额重新演算，因此不能假装走过本轮
     * {@link State#VALIDATED}；但仍要把这个一次性 context 置为结束，避免调用方
     * 拿同一个对象继续执行。NEW → FINISHED 是这条专用路径，不是跳过真实写入的校验。
     */
    void setReplayed() {
        if (state != State.NEW) {
            throw new IllegalStateException("只有尚未演算的命令可以标记为重放结束：当前 " + state);
        }
        state = State.FINISHED;
        replayed = true;
    }

    /**
     * 供只读演算（预览）结束后调用：把一次性 context 置为结束，<b>不表示发生过写入或重放</b>。
     *
     * <p>预览复用 {@code plan()} 但没有真正执行，成功时状态是 {@code VALIDATED}、被业务拒绝时仍是
     * {@code NEW}；两条路都必须封住，避免调用方拿同一个 context 再去执行。
     */
    void setPreviewed() {
        if (state == State.FINISHED) {
            throw new IllegalStateException("这次变更已经结束，不能再次标记预览结束：changeSetId="
                    + changeSetId);
        }
        state = State.FINISHED;
    }

    /**
     * 本次执行是否是对历史命令的幂等重放（调用方据此区分 {@code OK} 与 {@code DUPLICATE}）。
     *
     * <p>只读；{@link #setReplayed()} 之后为 {@code true}，真实执行完成后为 {@code false}。
     */
    public boolean replayed() {
        return replayed;
    }

    private static String describe(State state) {
        return switch (state) {
            case NEW -> "校验过";
            case VALIDATED -> "校验通过但还没执行";
            case FINISHED -> "执行完成";
        };
    }

    @Override
    public String toString() {
        return "ItemChangeContext[userId=" + userId + " reason=" + reason + " changeSetId=" + changeSetId
                + " state=" + state + " items=" + items.size() + " operator=" + operator + "]";
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ItemChangeContext that)) {
            return false;
        }
        return userId == that.userId && reason.equals(that.reason) && changeSetId.equals(that.changeSetId)
                && items.equals(that.items) && operator.equals(that.operator);
    }

    @Override
    public int hashCode() {
        return Objects.hash(userId, reason, changeSetId, items, operator);
    }
}
