package com.zyd.game.gameserver.user.idcard;

/**
 * 实名核验的结果码。
 *
 * <p><b>为什么是枚举而不是 boolean</b>：业务侧对不同的失败要回不同的提示
 * （「姓名或身份证错误」要用户改，而「第三方服务失败」不该让用户改），
 * 一个 boolean 会把这些压成同一句话。
 *
 * <p><b>哪些结果可以缓存</b>：见 {@link #needCache(ValidateResult)} —— 第三方服务失败、
 * 参数错误、解析不出结果这几类<b>不能</b>缓存，否则一次网络抖动会让该用户永久被拒。
 *
 * <p><b>并发</b>：枚举常量不可变。
 */
public enum ValidateResult {

    /** 姓名与身份证一致（唯一成功值）。 */
    ID_CARD_CORRECT,

    /** 姓名与身份证不一致，或查无此人。 */
    NAME_OR_ID_CARD_ERROR,

    /** 第三方返回「号码不存在」。 */
    ID_CARD_NOT_EXISTS,

    /** 参数不合法（姓名为空、号码格式不对等），请求根本没发出去。 */
    PARAM_ERROR,

    /** 请求第三方失败（网络、超时、非 2xx）。 */
    THIRD_SERVICE_POST_FAIL,

    /** 调用过程中抛了异常。 */
    ID_CARD_VALIDATE_EXCEPTION,

    /** 第三方返回了看不懂的结构（字段缺失 / 不是 JSON）。 */
    UN_DEFINE_THIRD_SERVICE_RESULT,

    /** 校验器自身状态不对（例如没配 URL）。 */
    VALIDATOR_INNER_ERROR;

    /** 是否核验通过。 */
    public boolean isSuccess() {
        return this == ID_CARD_CORRECT;
    }

    /**
     * 这个结果值不值得缓存。
     *
     * <p>只缓存「第三方给了明确答复」的那几种（通过 / 不一致 / 不存在）。其余是**我们这边**的
     * 临时故障，缓存会把「一次抖动」变成「这个人永远过不了实名」。
     */
    public static boolean needCache(ValidateResult result) {
        if (result == null) {
            return false;
        }
        return result == ID_CARD_CORRECT
                || result == NAME_OR_ID_CARD_ERROR
                || result == ID_CARD_NOT_EXISTS;
    }
}
