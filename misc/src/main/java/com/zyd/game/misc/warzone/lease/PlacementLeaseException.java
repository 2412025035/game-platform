package com.zyd.game.misc.warzone.lease;

/**
 * 控制面租约写操作的明确错误码（M1 §4.1）。
 *
 * <p>条件更新影响 0 行不是「内部错误」，必须能区分：行不存在、代次过期、状态不对。
 */
public final class PlacementLeaseException extends RuntimeException {

    public enum Code {

        /** 单元没有租约行（未导入静态归属）。 */
        NOT_FOUND,
        /** {@code OwnerEpoch} 与请求的 expectedEpoch 不一致：有人先切了。 */
        EPOCH_CONFLICT,
        /** 代次一致但状态不对（例如不是 ACTIVE 却 begin-drain、不是 FLUSHED 却 complete-handoff）。 */
        STATE_CONFLICT,
        /** 参数非法（operator/reason/target/epoch 等）。 */
        BAD_INPUT,
        /** 紧急强切未二次确认。 */
        CONFIRM_REQUIRED
    }

    private final Code code;

    public PlacementLeaseException(Code code, String message) {
        super(code.name() + "：" + message);
        this.code = code;
    }

    public Code code() {
        return code;
    }
}
