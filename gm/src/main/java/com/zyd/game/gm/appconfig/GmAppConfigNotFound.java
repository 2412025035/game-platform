package com.zyd.game.gm.appconfig;

/**
 * <b>这个键当前没有值可删</b>（HTTP 404）。
 *
 * <p>删除是幂等的，但页面要能区分「我删掉了」与「本来就没有」。静默成功会让操作员
 * 以为自己的动作生效了，而实际情况可能是「他删的是另一个环境的键」。
 */
public class GmAppConfigNotFound extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public GmAppConfigNotFound(String key) {
        super("键 " + key + " 当前没有值（可能已被删除，或环境/库配置对不上）");
    }
}
