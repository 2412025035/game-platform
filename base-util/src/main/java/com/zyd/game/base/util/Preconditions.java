package com.zyd.game.base.util;

/**
 * 前置校验：参数不满足条件时立刻抛出带<b>条件原文</b>的异常，而不是让错误在几十行之后
 * 以「NPE」或「越界」的形式出现。
 *
 * <h2>为什么消息里要带条件原文</h2>
 * 这类异常的消息常常只有一个 {@code "1 > 0"}（把布尔表达式原样传进来），
 * 单看这一句完全不知道是哪个类、哪个参数出了问题。压测端为此专门做了识别
 * （{@code com.zyd.game.windowbench.CliFailure.looksLikeFrameworkPrecondition}）：
 * 它靠「短消息 + 中间有比较运算符」这个形状把这类失败从「用户参数写错」里分出来，
 * 因为两者的处置完全不同 —— 前者要去改调用方代码，后者要去改命令行参数。
 * 所以<b>不要</b>把消息改成「参数不合法」这种笼统措辞：那会让这条识别失效。
 *
 * <h2>为什么不用 {@code assert}</h2>
 * {@code assert} 在 {@code -da}（生产默认）下完全不执行，等于校验不存在；
 * 而这里的校验点（窗口、actor 数、邮箱容量、缓冲区大小）都是"配错了要立刻说清楚"的量。
 *
 * <h2>与已删除的旧实现的关系</h2>
 * 语义逐条保持一致：条件不满足时抛 {@link IllegalArgumentException}，
 * 空引用抛 {@link NullPointerException}，带模板时按 {@code %s} 顺序替换。
 * 这样已有的调用点换过来之后，异常类型与消息文本都不变。
 *
 * <p>
 * 并发约定：全部是纯静态函数，无状态。
 */
public final class Preconditions {

    private Preconditions() {
    }

    /**
     * 条件必须为 {@code true}。
     *
     * @param expression 校验条件
     * @throws IllegalArgumentException 条件为 {@code false} 时（不带消息）
     */
    public static void checkArgument(boolean expression) {
        if (!expression) {
            throw new IllegalArgumentException();
        }
    }

    /**
     * 条件必须为 {@code true}。
     *
     * @param expression   校验条件
     * @param errorMessage 失败时的消息，按 {@link String#valueOf(Object)} 转换（可为 {@code null}）
     * @throws IllegalArgumentException 条件为 {@code false} 时
     */
    public static void checkArgument(boolean expression, Object errorMessage) {
        if (!expression) {
            throw new IllegalArgumentException(String.valueOf(errorMessage));
        }
    }

    /**
     * 条件必须为 {@code true}，消息按 {@code %s} 模板填充。
     * <p>
     * 模板里占位符少于参数个数时，多余的参数追加在方括号里（{@code "a [b, c]"}）——
     * 这是为了让「多传了参数」这件事在消息里可见，而不是被静默丢弃。
     *
     * @param expression         校验条件
     * @param errorMessageTemplate 含 {@code %s} 的模板
     * @param errorMessageArgs   依次填入占位符的参数
     * @throws IllegalArgumentException 条件为 {@code false} 时
     */
    public static void checkArgument(boolean expression, String errorMessageTemplate, Object... errorMessageArgs) {
        if (!expression) {
            throw new IllegalArgumentException(format(errorMessageTemplate, errorMessageArgs));
        }
    }

    /**
     * 引用不可为 {@code null}。
     *
     * @param reference 待校验引用
     * @param <T>       引用类型
     * @return 原样返回入参（便于写成 {@code this.x = checkNotNull(x)}）
     * @throws NullPointerException 为 {@code null} 时（不带消息）
     */
    public static <T> T checkNotNull(T reference) {
        if (reference == null) {
            throw new NullPointerException();
        }
        return reference;
    }

    /**
     * 引用不可为 {@code null}。
     *
     * @param reference    待校验引用
     * @param errorMessage 失败时的消息，按 {@link String#valueOf(Object)} 转换（可为 {@code null}）
     * @param <T>          引用类型
     * @return 原样返回入参
     * @throws NullPointerException 为 {@code null} 时
     */
    public static <T> T checkNotNull(T reference, Object errorMessage) {
        if (reference == null) {
            throw new NullPointerException(String.valueOf(errorMessage));
        }
        return reference;
    }

    /**
     * 引用不可为 {@code null}，消息按 {@code %s} 模板填充。
     *
     * @param reference           待校验引用
     * @param errorMessageTemplate 含 {@code %s} 的模板
     * @param errorMessageArgs     依次填入占位符的参数
     * @param <T>                  引用类型
     * @return 原样返回入参
     * @throws NullPointerException 为 {@code null} 时
     */
    public static <T> T checkNotNull(T reference, String errorMessageTemplate, Object... errorMessageArgs) {
        if (reference == null) {
            throw new NullPointerException(format(errorMessageTemplate, errorMessageArgs));
        }
        return reference;
    }

    /**
     * 把 {@code %s} 依次替换成参数；占位符用尽后多余的参数追加在方括号里。
     * <p>
     * 只支持 {@code %s}（不支持 {@code %d} / 宽度 / 精度）。刻意不委托
     * {@link String#format(String, Object...)}：后者的占位符语法丰富得多，
     * 于是"消息里恰好含 {@code %} 的文本"（例如某个百分号配置值）会被当成格式说明符，
     * 抛出一个与被校验条件毫无关系的异常 —— 这类失败最难查，因为它看起来像校验器本身坏了。
     */
    static String format(String template, Object... args) {
        String text = String.valueOf(template);
        StringBuilder out = new StringBuilder(text.length() + 16 * args.length);
        int copied = 0;
        int used = 0;
        while (used < args.length) {
            int placeholder = text.indexOf("%s", copied);
            if (placeholder < 0) {
                break;
            }
            out.append(text, copied, placeholder).append(args[used++]);
            copied = placeholder + 2;
        }
        out.append(text.substring(copied));
        if (used < args.length) {
            out.append(" [").append(args[used++]);
            while (used < args.length) {
                out.append(", ").append(args[used++]);
            }
            out.append(']');
        }
        return out.toString();
    }
}
