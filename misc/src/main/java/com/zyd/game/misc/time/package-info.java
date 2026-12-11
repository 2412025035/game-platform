/**
 * <b>时间参数</b>：表达式求值需要的上下文时间点（开服时间 / 注册时间），以及"谁能提供它们"的接口。
 *
 * <p><b>为什么在 {@code misc}</b>：区服、合服单元、用户三个角色都要提供同一组时间点，
 * 而求值方只认识"时间参数"。放在某个服的包里，另外两个角色只能复制（必然漂移）或反向依赖。
 *
 * <p><b>为什么只收三个类型</b>：外部的 {@code misc.timev2} 有 30 多个文件（{@code ITime_*} 系列
 * 时间表达式、{@code TimeFactory}、{@code RefreshTimeV2Service} …）。{@code game-platform/} 只用得到
 * "参数表 + 键 + 提供者"这三个；时间表达式本身要等玩法迁入时再一起重做（它们依赖
 * {@code TimeScope} 与 {@code DefineUtil} 的反射构造，那属于另一条线）。
 * <b>不要</b>为了"看起来完整"把 {@code ITime_*} 也搬进来 —— 没有消费方的实现只会变成需要跟着改的负债。
 *
 * <p><b>{@code keyName} 是跨实现的约定</b>：见 {@link com.zyd.game.misc.time.TimeParamKey}。
 *
 * <p><b>并发</b>：{@link com.zyd.game.misc.time.TimeParamKey} 不可变；{@link com.zyd.game.misc.time.TimeParam}
 * 不是线程安全的（一次性填充后交给求值方），{@link com.zyd.game.misc.time.TimeParamProvider} 的实现应无副作用。
 */
package com.zyd.game.misc.time;
