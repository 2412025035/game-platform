package com.zyd.game.actor.pool;

import java.util.Objects;

/**
 * 结构化 actor 标识，编码为三段 {@code actorType:variant:id}。
 * <p>
 * 业务代码只创建 key，不直接拼接字符串；由 runtime 统一编码成底层 actorId。
 *
 * <h2>三段各自的职责（改这里之前必读）</h2>
 * <ul>
 *   <li>{@code actorType}：<b>决定路由、lane、cap 与生命周期</b>。它对应唯一一个入口类，
 *       是「用哪个工厂、在哪个执行资源池、有没有类型级限流」的唯一依据；</li>
 *   <li>{@code variant}：类型内的<b>字符串数据分区</b>（例如 {@code feature} / {@code purpose}，
 *       不需要分区时填固定值 {@code main}）。它<b>不参与</b>路由、lane、cap 决策，
 *       只参与日志定位与诊断。之所以不用它做资源决策：它是动态的（活动 id、feature 名），
 *       按动态值分资源就是「新增类型必须配置」的老问题；</li>
 *   <li>{@code id}：业务主键，同 {@code actorType + variant} 下唯一，是串行执行的依据。</li>
 * </ul>
 *
 * <h2>约束</h2>
 * <ul>
 *   <li>{@code actorType} / {@code variant} 不能含 {@code ':'} —— 否则 {@link #decode(String)}
 *       拆错段；</li>
 *   <li>{@code variant} 是字符串，<b>不能</b>含 {@code ':'}；</li>
 *   <li>编码格式固定三段，多一段或少一段都视为非法（{@link #decode} 返回 {@code null}）。</li>
 * </ul>
 *
 * <h2>并发约定</h2>
 * 不可变；{@link #encode()} 的缓存是良性竞态（幂等写引用），不需要同步。
 */
public final class ActorKey {
    /**
     * actorId 的编码分隔符。公开成常量：调用方拼 id 时不该各自写死一个冒号。
     */
    public static final char SEPARATOR = ':';
    /**
     * actor 类型名。决定路由、lane、cap、生命周期。
     */
    private final String actorType;
    /**
     * 类型内的字符串数据分区。不参与路由与资源决策，只用于日志定位与诊断。
     */
    private final String variant;
    /**
     * 业务主键。同 {@code actorType + variant} 下串行的依据，必须稳定、不能随重连变化。
     */
    private final long id;
    /**
     * 编码结果的缓存（{@code null} = 还没算过）。{@link #encode()} 在<b>每一次提交</b>上被调用，
     * 而它原本每次都要拼三段字符串（含一次 {@code long→String}）。
     * <p>
     * <b>为什么允许非 final 字段</b>：其余字段不可变，编码结果由它们唯一决定，
     * 所以「并发重复计算」只会得到内容相同的字符串 —— 典型的良性竞态（幂等写引用）。
     * 引用写是原子的，读到的要么是 {@code null}（再算一次）、要么是一个已经完整构造的
     * {@link String}，不会看到「半个字符串」，因此不需要 volatile 或同步。
     */
    private String encoded;

    private ActorKey(String actorType, String variant, long id) {
        this.actorType = actorType;
        this.variant = variant;
        this.id = id;
    }

    /**
     * 创建结构化 actor key。入口校验 actorType / variant：含分隔符会让 {@link #decode} 拆错段。
     *
     * @throws IllegalArgumentException actorType / variant 为空或含分隔符 ':' 时抛出，
     *                                  保证 {@link #encode()} 与 {@link #decode(String)} 严格互逆。
     */
    public static ActorKey of(String actorType, String variant, long id) {
        requireSegment(actorType, "actorType");
        requireSegment(variant, "variant");
        return new ActorKey(actorType, variant, id);
    }

    private static void requireSegment(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(fieldName + " must not be blank");
        }
        if (value.indexOf(SEPARATOR) >= 0) {
            throw new IllegalArgumentException(fieldName + " must not contain '" + SEPARATOR + "'");
        }
    }

    /**
     * 解析统一编码的 actorId。段数必须恰好为三：多一段或少一段都说明拼 id 的地方写错了。
     * <p>
     * 只接受严格的 {@code actorType:variant:id} 三段格式；多余分隔符视为非法。
     *
     * @return 无法解析时返回 null。
     */
    public static ActorKey decode(String encoded) {
        if (encoded == null) {
            return null;
        }
        int first = encoded.indexOf(SEPARATOR);
        if (first <= 0) {
            return null;
        }
        int second = encoded.indexOf(SEPARATOR, first + 1);
        if (second <= first + 1 || encoded.indexOf(SEPARATOR, second + 1) >= 0) {
            return null;
        }
        long id;
        try {
            id = Long.parseLong(encoded.substring(second + 1));
        } catch (NumberFormatException e) {
            return null;
        }
        return new ActorKey(
                encoded.substring(0, first),
                encoded.substring(first + 1, second),
                id
        );
    }

    /**
     * actor 类型名。它决定路由、lane、cap 与生命周期 —— 是本类唯一参与资源决策的段。
     */
    public String actorType() {
        return actorType;
    }

    /**
     * 类型内的字符串数据分区（{@code feature} / {@code purpose} / 固定值 {@code main}）。
     * <p>
     * <b>不参与</b>路由、lane、cap 决策；只用于日志定位与诊断。
     */
    public String variant() {
        return variant;
    }

    /**
     * 业务主键。同一 {@code actorType + variant} 下唯一。
     */
    public long id() {
        return id;
    }

    /**
     * 编码为统一 actorId。格式固定为 {@code actorType:variant:id}，是跨模块的字符串契约。
     * <p>
     * 因为 {@link #of(String, String, long)} 已拒绝含分隔符的段，本编码与
     * {@link #decode(String)} 严格互逆，可安全用于 map key 与日志定位。
     * <p>
     * <b>结果缓存一次</b>：本方法在<b>每一次提交</b>上被调用（{@code ActorManager} 的路由与入队各要一次），
     * 而 key 不可变、编码结果由字段唯一决定，所以缓存安全且没有失效条件（见 {@link #encoded}）。
     */
    public String encode() {
        String cached = encoded;
        if (cached == null) {
            cached = actorType + SEPARATOR + variant + SEPARATOR + id;
            encoded = cached;
        }
        return cached;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ActorKey that)) {
            return false;
        }
        return id == that.id && actorType.equals(that.actorType) && variant.equals(that.variant);
    }

    @Override
    public int hashCode() {
        return Objects.hash(actorType, variant, id);
    }

    @Override
    public String toString() {
        return encode();
    }
}
