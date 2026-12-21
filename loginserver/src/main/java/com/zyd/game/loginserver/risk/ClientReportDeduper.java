package com.zyd.game.loginserver.risk;

import java.util.concurrent.atomic.AtomicLong;

import com.zyd.game.redis.RedisNode;

/**
 * <b>客户端上报的去重（按 {@code reportId}）</b>：同一个上报只被接受一次。
 *
 * <h2>为什么服务端必须去重</h2>
 * 移动网络断线是常态：客户端没收到响应就会重发，同一条埋点可能到 2~3 次。
 * 客户端 SDK 做幂等（生成稳定的 {@code reportId}），但服务端不能信它「只发一次」：
 * 计数、窗口聚合都被重复数据污染，而且这是最容易的一处「不可信输入」。
 *
 * <h2>为什么用「仅当键不存在时写入」</h2>
 * 一条命令完成「查 + 占位」，没有竞态；窗口用 TTL 自然过期（默认 10 分钟，
 * 比客户端的最长重试间隔还长，重发一定能被挡住）。
 *
 * <h2>fail-open</h2>
 * 存储不可用时<b>接受</b>这条上报（宁可多算一次，也不因存储抖动丢数据）：
 * 上报是分析数据，不是安全决策的输入。
 *
 * <p><b>并发</b>：依赖 {@link RedisNode} 的原子命令；计数用原子变量。
 */
public final class ClientReportDeduper {

    /** 去重键前缀：{@code rp_<product>_<reportId>}。 */
    static final String KEY_PREFIX = "rp_%s_%s";

    /** 默认去重窗口：10 分钟（设计文档 §7.3）。 */
    public static final int DEFAULT_WINDOW_SECONDS = 600;

    /** reportId 的形态：客户端生成的不透明短串。 */
    private static final java.util.regex.Pattern REPORT_ID = java.util.regex.Pattern.compile("[A-Za-z0-9_-]{8,64}");

    private final RedisNode redis;

    private final String product;

    private final int windowSeconds;

    private final AtomicLong duplicates = new AtomicLong();

    private final AtomicLong failures = new AtomicLong();

    public ClientReportDeduper(RedisNode redis, String product) {
        this(redis, product, DEFAULT_WINDOW_SECONDS);
    }

    public ClientReportDeduper(RedisNode redis, String product, int windowSeconds) {
        if (redis == null) {
            throw new IllegalArgumentException("redis 不能为空");
        }
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("windowSeconds 必须为正");
        }
        this.redis = redis;
        this.product = product == null || product.isBlank() ? "default" : product.trim();
        this.windowSeconds = windowSeconds;
    }

    /**
     * 这条上报是否应该处理。
     *
     * @param reportId 客户端生成的稳定 id；为空或形态非法时<b>视为重复</b>（丢弃）
     * @return {@code true} = 第一次见到，应当处理；{@code false} = 重复或非法
     */
    public boolean accept(String reportId) {
        if (reportId == null || !REPORT_ID.matcher(reportId).matches()) {
            return false;
        }
        String key = String.format(KEY_PREFIX, product, reportId);
        try {
            // expected=null：仅当键不存在时写入（原子「查 + 占位」）。
            if (redis.compareAndSet(key, null, "1", windowSeconds)) {
                return true;
            }
            duplicates.incrementAndGet();
            return false;
        } catch (RuntimeException e) {
            // 存储不可用：接受（fail-open），只计数。
            failures.incrementAndGet();
            return true;
        }
    }

    /** 被挡住的重复条数。 */
    public long duplicates() {
        return duplicates.get();
    }

    /** 存储失败的次数。 */
    public long failures() {
        return failures.get();
    }
}
