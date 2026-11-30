package com.zyd.game.gm.configparam;

/**
 * <b>该键当前没有生效的覆盖可撤销</b>（HTTP 404）。
 *
 * <p>触发条件：撤销请求打到一个本来就没有覆盖的键上（或覆盖已经到期/已被别人撤销）。
 * 后果：不改任何数据。
 *
 * <p><b>为什么不是「静默成功」</b>：撤销是幂等的，但页面要能区分「我撤掉了」与
 * 「本来就没有」。静默回 200 会让操作员以为自己的动作生效了，
 * 而实际情况可能是「他撤的是另一个环境的键」—— 那需要重新核对，不是一句「成功」能带过的。
 */
public class NoActiveOverrideException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public NoActiveOverrideException(String key) {
        super("键 " + key + " 当前没有生效的覆盖，没有可撤销的内容");
    }
}
