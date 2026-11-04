package com.zyd.game.actor.pool;

import java.util.Objects;

/**
 * 结构化 actor 标识。我把 actorId 拆成 module/type/id 三段，好让路由、额度、回收都能按前两段分组。
 * <p>
 * 业务代码只创建 key，不直接拼接字符串；由 runtime 统一编码成底层 actorId。
 */
public final class ActorKey {
    /**
     * actorId 的编码分隔符。我把它公开成常量：调用方拼 id 时不该各自写死一个冒号。
     */
    public static final char SEPARATOR = ':';
    /**
     * 模块名。我用它做逻辑域隔离，也是模块并发额度的分组键。
     */
    private final String module;
    /**
     * 类型名。我在模块内用它继续细分：同一模块的 team 与 user 是两种不同的 actor。
     */
    private final String type;
    /**
     * 业务主键。我用它做同 actorId 串行的依据，所以它必须稳定、不能随重连变化。
     */
    private final long id;
    /**
     * 编码结果的缓存（{@code null} = 还没算过）。{@link #encode()} 在<b>每一次提交</b>上被调用，
     * 而它原本每次都要拼三段的字符串（{@code module + ':' + type + ':' + id}，含一次 {@code long→String}）。
     * <p>
     * <b>为什么允许非 final 字段</b>：{@code ActorKey} 其余字段都不可变，编码结果由它们唯一决定，
     * 所以"并发重复计算"只会得到内容相同的字符串 —— 这是典型的<b>良性竞态</b>（幂等写引用）。
     * 引用写是原子的，读到的要么是 {@code null}（再算一次）、要么是一个已经完整构造的 {@link String}，
     * 不会看到"半个字符串"，因此不需要 volatile 或同步。
     */
    private String encoded;

    private ActorKey(String module, String type, long id) {
        this.module = module;
        this.type = type;
        this.id = id;
    }

    /**
     * 创建结构化 actor key。我在入口校验 module/type：含分隔符会让 {@link #decode} 拆错段。
     *
     * @throws IllegalArgumentException module/type 为空或含分隔符 ':' 时抛出，
     *                                  保证 {@link #encode()} 与 {@link #decode(String)} 严格互逆。
     */
    public static ActorKey of(String module, String type, long id) {
        requireSegment(module, "module");
        requireSegment(type, "type");
        return new ActorKey(module, type, id);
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
     * 解析统一编码的 actorId。我要求段数恰好为三：多一段或少一段都说明拼 id 的地方写错了。
     * <p>
     * 只接受严格的 {@code module:type:id} 三段格式；多余分隔符视为非法。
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
     * 模块名。我用它做逻辑域隔离：不同模块的 actor 不该互相影响。
     */
    public String module() {
        return module;
    }

    /**
     * 类型名。我在模块内用它继续细分，同模块的不同类型是两种 actor。
     */
    public String type() {
        return type;
    }

    /**
     * 业务主键。我用它定位具体那个 actor，所以它必须在同一 module/type 下唯一。
     */
    public long id() {
        return id;
    }

    /**
     * 编码为统一 actorId。我把格式固定成 {@code module:type:id}，它是跨模块的字符串契约。
     * <p>
     * 因为 {@link #of(String, String, long)} 已拒绝含分隔符的 module/type，本编码与
     * {@link #decode(String)} 严格互逆，可安全用于 map key 与日志定位。
     * <p>
     * <b>结果缓存一次</b>：本方法在<b>每一次提交</b>上被调用（{@code ActorManager} 的路由与入队各要一次），
     * 而 key 不可变、编码结果由字段唯一决定，所以缓存安全且没有失效条件（见 {@link #encoded}）。
     */
    public String encode() {
        String cached = encoded;
        if (cached == null) {
            cached = module + SEPARATOR + type + SEPARATOR + id;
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
        return id == that.id && module.equals(that.module) && type.equals(that.type);
    }

    @Override
    public int hashCode() {
        return Objects.hash(module, type, id);
    }

    @Override
    public String toString() {
        return encode();
    }
}