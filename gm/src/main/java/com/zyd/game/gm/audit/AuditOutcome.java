package com.zyd.game.gm.audit;

/**
 * 一次请求的结论分类。
 *
 * <p><b>为什么不用「4xx / 5xx」这种粗分类</b>：401 与 403 在运维上的含义完全不同 ——
 * 前者是「凭据不对」（可能是爆破），后者是「凭据对但没权限」（可能是越权试探）。
 * 把它们并成一个 {@code CLIENT_ERROR}，看日志的人就得回去读状态码才知道发生了什么。
 *
 * <p>状态码映射是纯函数，构造入口只有 {@link #classify(int)}：
 * 不允许调用方自己编一个 outcome，否则同一种情况在不同过滤链位置上会记成不同值。
 */
public enum AuditOutcome {

    /** 2xx / 3xx：请求被处理。 */
    OK,

    /** 401：没有凭据或凭据无效。连续出现即口令爆破信号。 */
    UNAUTHENTICATED,

    /** 403：已认证但权限不足，或访问了未登记的路径。 */
    FORBIDDEN,

    /** 其余 4xx：请求本身有问题（路径不存在、参数错）。 */
    CLIENT_ERROR,

    /** 5xx：服务端出错。这类要连异常摘要一起看。 */
    SERVER_ERROR,

    /** 状态码不可用（响应未提交或过滤器链异常中断）。 */
    UNKNOWN;

    /**
     * 由 HTTP 状态码判定结论。
     *
     * @param status 状态码；{@code <= 0} 视为不可用
     * @return 分类结果，永不为 {@code null}
     */
    public static AuditOutcome classify(int status) {
        if (status <= 0) {
            return UNKNOWN;
        }
        if (status < 400) {
            return OK;
        }
        if (status == 401) {
            return UNAUTHENTICATED;
        }
        if (status == 403) {
            return FORBIDDEN;
        }
        if (status < 500) {
            return CLIENT_ERROR;
        }
        return SERVER_ERROR;
    }
}
