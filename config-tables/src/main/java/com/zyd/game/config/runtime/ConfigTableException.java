package com.zyd.game.config.runtime;

/**
 * <b>配置产物不可用</b>：清单缺失、哈希不符、文件缺失、某张表没被清单覆盖。
 *
 * <p><b>为什么是 RuntimeException 而不是受检异常</b>：调用点在启动链与热更换快照的入口，
 * 它们对这类失败只有一种处置 —— 中止这次装载并保留旧快照。包成受检异常只会逼出一层
 * {@code try { } catch { throw new IllegalStateException(e) }} 的样板，信息反而被埋。
 *
 * <p><b>消息里必须带证据</b>：期望哈希与实际哈希、缺的是哪张表、哪个文件 ——
 * 「配置加载失败」这句话本身无法定位问题，读的人还要回来读代码。
 *
 * <p><b>并发</b>：异常对象创建后只读。
 */
public class ConfigTableException extends RuntimeException {

    public ConfigTableException(String message) {
        super(message);
    }

    public ConfigTableException(String message, Throwable cause) {
        super(message, cause);
    }
}
