package com.zyd.game.gm.audit;

/**
 * 一条审计记录（不可变）。
 *
 * <p><b>字段口径</b>（读审计表的人按这个理解，不要按列名猜）：
 *
 * <ul>
 * <li>{@code operator}：认证后的登录名；<b>未认证请求固定为 {@link #ANONYMOUS}</b>。
 * 用 {@code -} 而不是 {@code null}，是因为「谁都不知道」与「字段没写」要能区分开；</li>
 * <li>{@code path}：请求路径，<b>不含查询串</b>。查询串可能带 token 或用户输入；</li>
 * <li>{@code occurredAtMs}：请求<b>结束</b>时刻。用结束时刻是因为审计要能回答
 * 「这条记录对应哪次处理」——开始时刻相同的两个并发请求会撞在一起；</li>
 * <li>{@code durationMs}：处理耗时，<b>包含被拒绝的请求</b>。
 * 401 的耗时也值得看：异常慢可能意味着认证链路在等某个外部依赖。</li>
 * </ul>
 *
 * @param occurredAtMs 结束时刻的毫秒时间戳
 * @param operator     操作员登录名，未认证为 {@code -}
 * @param method       HTTP 方法
 * @param path         不含查询串的路径
 * @param status       HTTP 状态码
 * @param outcome      结论分类
 * @param durationMs   处理耗时（毫秒）
 * @param clientIp     对端地址
 * @param userAgent    UA 摘要，可为 {@code null}
 * @param detail       失败摘要，可为 {@code null}；不得包含凭据与请求体
 */
public record AuditEntry(
        long occurredAtMs,
        String operator,
        String method,
        String path,
        int status,
        AuditOutcome outcome,
        int durationMs,
        String clientIp,
        String userAgent,
        String detail) {

    /** 未认证请求的操作员占位值。 */
    public static final String ANONYMOUS = "-";

    /** 数据库列宽；超长在构造期截断，避免驱动层的「数据过长」把审计本身弄失败。 */
    static final int MAX_OPERATOR = 64;
    static final int MAX_METHOD = 8;
    static final int MAX_PATH = 255;
    static final int MAX_CLIENT_IP = 64;
    static final int MAX_USER_AGENT = 255;
    static final int MAX_DETAIL = 512;

    /**
     * 规范化可选字段：截断到列宽、空白转 {@code null}。
     *
     * <p>为什么在构造函数里做而不是在写库时做：失败路径（比如 500）本来就容易遇到
     * 超长堆栈摘要，如果那时才截断，写库失败会把审计缺口放在最需要它的时刻。
     */
    public AuditEntry {
        operator = truncate(operator, MAX_OPERATOR, ANONYMOUS);
        method = truncate(method, MAX_METHOD, "?");
        path = truncate(path, MAX_PATH, "/");
        clientIp = truncate(clientIp, MAX_CLIENT_IP, "?");
        userAgent = truncate(userAgent, MAX_USER_AGENT, null);
        detail = truncate(detail, MAX_DETAIL, null);
        if (outcome == null) {
            throw new IllegalArgumentException("outcome 不能为 null（用 AuditOutcome.classify 得到）");
        }
    }

    private static String truncate(String value, int max, String fallback) {
        if (value == null) {
            return fallback;
        }
        String trimmed = value.isBlank() ? null : value;
        if (trimmed == null) {
            return fallback;
        }
        return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
    }
}
