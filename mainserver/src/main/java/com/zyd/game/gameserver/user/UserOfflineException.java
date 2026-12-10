package com.zyd.game.gameserver.user;

/** 目标用户已离线：任务投递时抛出，由调用方按「没投出去」处置。 */
public class UserOfflineException extends RuntimeException {
    private static final long serialVersionUID = 5825459294555179492L;

    public UserOfflineException() {
    }

    public UserOfflineException(String message) {
        super(message);
    }

    public UserOfflineException(String message, Throwable cause) {
        super(message, cause);
    }

    public UserOfflineException(Throwable cause) {
        super(cause);
    }

    public UserOfflineException(String message, Throwable cause, boolean enableSuppression, boolean writableStackTrace) {
        super(message, cause, enableSuppression, writableStackTrace);
    }
}
