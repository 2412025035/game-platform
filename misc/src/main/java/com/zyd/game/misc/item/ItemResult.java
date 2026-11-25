package com.zyd.game.misc.item;

/**
 * <b>一次物品变更的结果码</b>：调用方按它决定「提示玩家 / 重试 / 改配置」。
 *
 * <h2>为什么没有 {@code EXCEPTION}</h2>
 * 存储故障<b>抛异常</b>（{@code DataAccessException}），不折成结果码 —— 折了之后
 * 调用方会写 {@code if (result != SUCCESS) 当作没发}，把「库挂了」和「物品不存在」
 * 混成同一件事。结果码只表达<b>业务结论</b>。
 */
public enum ItemResult {

    /** 成功。 */
    SUCCESS(true),

    /** 参数不合法（数量非正、userId 非正等）。属于调用方错误，重试无用。 */
    PARAM_ERROR(false),

    /** 定义不存在（配置漏了 / 版本不一致）。改配置，不要重试。 */
    DEFINE_NOT_EXIST(false),

    /** 定义存在但已停用。 */
    DEFINE_DISABLED(false),

    /** 持有量不足（扣减 / 转移的来源不够）。 */
    NOT_ENOUGH(false),

    /** 会超过定义上限。整笔拒绝，不做部分发放。 */
    EXCEED_LIMIT(false);

    private final boolean success;

    ItemResult(boolean success) {
        this.success = success;
    }

    public boolean isSuccess() {
        return success;
    }
}
