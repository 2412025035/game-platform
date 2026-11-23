package com.zyd.game.engine.handler;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 一次「处理器资源重载」的结果：<b>参与几个、成功几个、失败的是谁</b>。
 *
 * <p><b>为什么要有这个类</b>：重载过去是 {@code void}，而管理命令 {@code reload_proto} 的应答
 * 无论成败都回 {@code SUCCESS} —— 协议文件坏了、路径没了、一个处理器都没重载成功，GM 看到的仍是
 * {@code SUCCESS}，只有翻日志才知道。这里把失败收进一个可以回包的值：
 * 命令按 {@link #isSuccess()} 决定回 {@code SUCCESS} 还是 {@code EXECUTE_FAIL}，
 * 正文用 {@link #summary()} 直接带上失败的 type 与根因。
 *
 * <p><b>为什么重载本身不抛异常</b>：一个处理器的资源坏了不该让其余处理器不重载
 * （与 {@code ProtobufDescriptorPool} 的「单个 .ds 解析失败只记日志」是同一条取舍）。
 * 但失败是<b>被收集</b>而不是<b>被吞掉</b>：只要有一个失败，{@link #failures()} 就一定有内容，
 * 且一定会出现在命令应答里 —— 这两条是本类存在的全部理由。
 *
 * <p><b>不可变</b>：构造后不再变化，可以安全地跨线程传递（重载在会话 lane 上执行，
 * 结果可能被另一条命令的处理线程读到）。
 */
public final class ResourceReloadReport {

    private final int handlerCount;

    private final List<String> failures;

    /**
     * @param handlerCount 参与重载的处理器个数（{@code null} 槽位不算）
     * @param failures     失败明细，每条形如 {@code type=3(com.x.Y): 根因}；空表示全部成功
     */
    ResourceReloadReport(int handlerCount, List<String> failures) {
        this.handlerCount = handlerCount;
        this.failures = Collections.unmodifiableList(new ArrayList<String>(failures));
    }

    /** 参与重载的处理器个数。 */
    public int handlerCount() {
        return handlerCount;
    }

    /** 失败明细（不可变）。空表示全部成功。 */
    public List<String> failures() {
        return failures;
    }

    /** 失败条数。 */
    public int failureCount() {
        return failures.size();
    }

    /** 是否全部成功 —— 命令应答码直接按它选 {@code SUCCESS} / {@code EXECUTE_FAIL}。 */
    public boolean isSuccess() {
        return failures.isEmpty();
    }

    /**
     * 一行摘要，直接作为管理应答的正文。
     *
     * <p>成功时形如 {@code handlers=4 failures=0}；失败时把明细接在后面 ——
     * GM 工具只显示这一行，让它自己去看日志等于没做这件事。
     */
    public String summary() {
        StringBuilder sb = new StringBuilder(64);
        sb.append("handlers=").append(handlerCount).append(" failures=").append(failures.size());
        if (!failures.isEmpty()) {
            sb.append(' ').append(failures);
        }
        return sb.toString();
    }

    @Override
    public String toString() {
        return "<ResourceReloadReport> " + summary();
    }
}
