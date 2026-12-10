package com.zyd.game.gameserver.user.idcard;

/**
 * <b>实名核验的端口</b>：给「姓名 + 身份证号」一个结果码。
 *
 * <p>实现可以有多个（HTTP 第三方、本地模拟、测试替身），业务只依赖这个接口。
 * 调用方必须自己决定「关掉核验时怎么办」—— 见 {@code UserHandler} 里
 * {@code UseIdCardValidator} 那个开关。
 *
 * <p><b>实现约定</b>：不得抛异常。任何失败都要映射成 {@link ValidateResult} 的一个值
 * （网络问题 → {@code THIRD_SERVICE_POST_FAIL}，解析不出 → {@code UN_DEFINE_THIRD_SERVICE_RESULT}）。
 * 理由：调用点分布在登录与实名校验两条链路上，抛异常会让「第三方挂了」表现为
 * 「用户登录崩了」，而它本该只是「这次核验没做成」。
 *
 * <p><b>并发</b>：实现必须可跨线程共享（登录会在不同会话的串行上下文里调它）。
 */
public interface IdCardValidator {

    /**
     * 核验姓名与身份证是否一致。
     *
     * @param name    真实姓名；为 {@code null} / 空时返回 {@link ValidateResult#PARAM_ERROR}
     * @param idCard  身份证号；格式不合法时返回 {@link ValidateResult#PARAM_ERROR}
     * @return 结果码，永远不为 {@code null}
     */
    ValidateResult validate(String name, String idCard);
}
