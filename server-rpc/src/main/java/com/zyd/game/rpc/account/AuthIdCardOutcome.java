package com.zyd.game.rpc.account;

/**
 * 实名的结果码（{@code account.authIdCard}）。
 *
 * <p><b>为什么是枚举而不是游戏服的结果码常量</b>：契约属于 {@code server-rpc}，
 * 不应依赖 {@code mainserver} 的 {@code UserResultConst}（那会把游戏服的编号体系
 * 变成跨进程协议）。两侧各自把本枚举映射到自己的返回码 / HTTP 状态。
 *
 * <p><b>线格式用显式的 {@link #wireId()}，不用 ordinal</b>：枚举重排或插入新值
 * 时 ordinal 会悄悄改变含义，而显式 id 一旦改变会被编解码用例当场发现。
 */
public enum AuthIdCardOutcome {

    /** 核验通过并已写入实名。 */
    OK(1),

    /** 姓名格式不合法。 */
    NAME_NOT_FORMAT(2),

    /** 身份证号格式不合法。 */
    ID_CARD_NOT_FORMAT(3),

    /** 该账号已实名（幂等：直接返回，不改写）。 */
    ALREADY_AUTHENTICATED(4),

    /** 姓名与身份证不一致，或查无此人。 */
    NAME_OR_ID_CARD_ERROR(5),

    /** 第三方返回「号码不存在」。 */
    ID_CARD_NOT_EXISTS(6),

    /** 第三方服务失败（网络 / 超时 / 非 2xx）。 */
    THIRD_SERVICE_FAILED(7),

    /** 服务端内部错误（未配置核验地址、库异常等）。 */
    SERVER_ERROR(8),

    /** 请求参数非法。 */
    PARAM_ERROR(9);

    private final int wireId;

    AuthIdCardOutcome(int wireId) {
        this.wireId = wireId;
    }

    public int wireId() {
        return wireId;
    }

    /**
     * 按线格式 id 反解。
     *
     * @throws IllegalArgumentException id 未定义（两端版本不一致）
     */
    public static AuthIdCardOutcome fromWireId(int id) {
        for (AuthIdCardOutcome outcome : values()) {
            if (outcome.wireId == id) {
                return outcome;
            }
        }
        throw new IllegalArgumentException("未定义的实名结果码：" + id + "（两端版本不一致？）");
    }
}
