package com.zyd.game.misc.time;

/**
 * <b>能提供时间参数的上下文</b>：区服、合服单元、用户各自知道自己那部分时间点。
 *
 * <p><b>为什么用回调而不是让求值方去查</b>：求值方（{@code ITime_*}）只认识"时间参数"，
 * 不该认识"区服"或"用户"；反过来，区服/用户不该为了被求值而依赖求值框架。
 * 这个接口就是两边唯一的交点：谁有上下文谁实现，谁要算时间谁调用。
 *
 * <p><b>契约</b>：实现必须把<b>自己知道的那部分</b>写进传入的 {@link TimeParam}，
 * 不要清空它 —— 多个提供者会被依次调用，后一个不该抹掉前一个的值。
 *
 * <p><b>并发</b>：实现应当无副作用（只读自身状态 + 写传入的参数表），可被任意线程调用。
 *
 * <p><b>现状（2026-11-12）</b>：{@code game-platform/mainserver} 里 {@code User} / {@code Zone} /
 * {@code ZoneUnit} 实现了本接口，但 {@code game-platform/} 内<b>还没有调用方</b> ——
 * 真正消费它的是尚未迁入的玩法表达式（原 {@code zz/**}）。所以这一层是"把能力入口留住"，
 * 不是死代码：接回玩法时不需要再改这三个类型。
 */
public interface TimeParamProvider {

    /** 把本对象知道的时间点写进 {@code timeParams}（不要清空已有内容）。 */
    void exportTimeParam(TimeParam timeParams);
}
