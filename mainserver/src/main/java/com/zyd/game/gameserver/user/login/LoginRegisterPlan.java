package com.zyd.game.gameserver.user.login;

import com.zyd.game.gameserver.constant.ResultConst;

/**
 * 「一次登录注册」在<b>引擎 lane</b> 上所需的<b>最小契约</b>（自有类型）。
 *
 * <h2>为什么需要它</h2>
 * 登录编排（校验 → 注册 / 失败回调）原先只存在于外部任务框架的注册会话接口里，
 * 于是 {@link LocalRegisterDriver} 必须 import 那套框架的三个类型才能驱动它。而 lane 驱动
 * <b>真正用到的只有三个方法</b>：
 * <ol>
 *   <li>{@link #validate} —— 校验（含建号/预处理）；</li>
 *   <li>{@link #onRejected} —— 校验失败时的回包 + 关会话；</li>
 *   <li>{@link #register} —— 注册主体（取/建 User、顶号判定、置已验证、发成功回包）。</li>
 * </ol>
 * 把这三点抽成自有接口之后：<b>自有引擎的登录链不再依赖外部任务框架的类型体系</b>，
 * {@link AbstractLoginRegistrar} 只实现这一份契约（那套框架已于 2026-11-16 退出）。
 *
 * <h2>它不是什么</h2>
 * 它<b>不是</b>「userjob 的替代品」：userjob 那套还管跨进程投递、假用户、本地消费，
 * 那些能力不在本接口范围内（归宿见 {@code archive/module-docs/mainserver/external-dependencies.md} §2.4.1 的 B 类与 RPC04）。
 * 本接口只覆盖「本进程内、按会话串行地完成一次登录注册」。
 *
 * <h2>并发</h2>
 * 由 {@link LocalRegisterDriver} 投递到会话 lane 上执行，<b>同一会话严格 FIFO</b>；
 * 实现方不需要自己加锁，但不能假设「不同会话会被串行」。
 */
public interface LoginRegisterPlan {

    /**
     * 校验一次登录。
     *
     * @param sessionHandle 会话句柄（注册成功后业务属性会绑到它上面）
     * @return 校验结果；<b>不要返回 {@code null}</b>（返回 null 会被当成「通过」，那是静默放行）
     */
    Validation validate(LoginSessionHandle sessionHandle);

    /**
     * 校验失败：回一条登录失败应答并关闭会话。
     *
     * <p><b>为什么必须由实现方负责</b>：失败码与文案的翻译（{@code translateText}）在实现方手里；
     * 驱动方只负责「决定这是失败」，不负责「怎么告诉客户端」。
     *
     * @param resultConst 失败原因
     * @param failTextUId 文案 id（由实现方翻译成本地化文本）
     */
    void onRejected(LoginSessionHandle sessionHandle, ResultConst resultConst, int failTextUId);

    /**
     * 注册主体：取/建 User、顶号判定、置已验证、发登录成功回包、派发登录事件。
     *
     * @param preMachineLocationInfo 上次登录的机器位置（用于离线对象「同机复用 / 换机销毁」判定）；
     *                               本地驱动传空串 —— 更保守，倾向销毁而不是复用
     */
    void register(LoginSessionHandle sessionHandle, String preMachineLocationInfo);

    /**
     * 校验结果。
     *
     * <p><b>为什么自带一个类型而不是复用外部任务框架的校验结果</b>：
     * 那个类型的字段语义（会话标识）只对那套框架有意义，
     * lane 路径用不到它；而它出现在自有接口上就等于把那套框架又拉回来。
     */
    final class Validation {

        /** 通过（无失败码）。 */
        static final Validation OK = new Validation(true, null, 0);

        /** 是否通过。 */
        final boolean success;

        /** 失败原因；{@link #success} 为 {@code true} 时是 {@code null}。 */
        final ResultConst resultConst;

        /** 失败文案 id；{@link #success} 为 {@code true} 时无意义。 */
        final int failTextUId;

        private Validation(boolean success, ResultConst resultConst, int failTextUId) {
            this.success = success;
            this.resultConst = resultConst;
            this.failTextUId = failTextUId;
        }

        /** 失败结果。 */
        static Validation failed(ResultConst resultConst, int failTextUId) {
            if (resultConst == null) {
                // 明确失败：没有失败码的「失败」到不了客户端（回包里没有 resultConst），
                // 现象是「登录失败但客户端不知道原因」，比抛异常难查得多。
                throw new IllegalArgumentException("<LoginRegisterPlan> 失败结果必须带 resultConst");
            }
            return new Validation(false, resultConst, failTextUId);
        }
    }
}
