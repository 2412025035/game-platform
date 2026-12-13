package com.zyd.game.gameserver.user.item;

/** 预览后库存实例/修订或定义发生变化；确定尚未执行，要求重新预览。 */
public final class ItemPreviewStaleException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public static final String REASON = "PREVIEW_STALE";

    public ItemPreviewStaleException(String message) {
        super(message);
    }
}
