package com.zyd.game.gm.audit;

import java.io.IOException;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

/**
 * 把每条请求的结论写进审计表。
 *
 * <p><b>在过滤链里的位置</b>：<b>Basic 认证之前</b>（见 {@code GmSecurityConfig}）。
 * 这个位置是刻意的：
 *
 * <ul>
 * <li>放在 Basic 之后 → 口令错误时 {@code BasicAuthenticationFilter} 直接
 * {@code commence(401)} 并返回，链不再往下走，于是「谁在爆破」这类最该记的事件<b>记不到</b>；</li>
 * <li>放在 Basic 之前 → 本过滤器包住 Basic，无论成功、401 还是 403 都会回到
 * {@link #doFilterInternal} 的收尾逻辑；认证成功时 {@code SecurityContextHolder} 里的
 * 认证信息在整条链（含本过滤器）执行完之前不会被清掉，所以这里读得到操作员。</li>
 * </ul>
 *
 * <p><b>异常怎么记</b>：过滤器链里抛出的异常不会被 MVC 转成错误响应，容器会回 500，
 * 而此刻 {@code response.getStatus()} 往往还是 200。所以异常路径上把状态按 500 记，
 * 并把异常类名与摘要写进 {@code detail} —— 否则审计表会出现「200 但结论是 SERVER_ERROR」
 * 这种自相矛盾的行。
 *
 * <p><b>失败不影响响应</b>：写入失败只打 WARN（见 {@link AuditStore} 的约定）。
 * 代价是这段时间审计有缺口，缺口的位置就是那条 WARN 的时间戳。
 *
 * <p><b>并发</b>：无状态，可跨请求线程复用。
 */
public final class AuditFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(AuditFilter.class);

    private final AuditStore store;
    private final List<String> skipPaths;

    public AuditFilter(AuditStore store, List<String> skipPaths) {
        if (store == null) {
            throw new IllegalArgumentException("store 不能为 null");
        }
        this.store = store;
        this.skipPaths = skipPaths == null ? List.of() : List.copyOf(skipPaths);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        for (String skip : skipPaths) {
            if (skip != null && !skip.isBlank() && path != null && path.startsWith(skip)) {
                return true;
            }
        }
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long startMs = System.currentTimeMillis();
        Throwable failure = null;
        try {
            chain.doFilter(request, response);
        } catch (Throwable error) {
            // 记下来再往上抛：吞掉异常会改变容器的错误处理结果（本该 500 变成正常返回）。
            failure = error;
            throw error;
        } finally {
            record(request, response, startMs, failure);
        }
    }

    /**
     * 记录的路径：显式截掉查询串。
     *
     * <p>按 Servlet 规范 {@code getRequestURI()} 本来就不含查询串，但这里不依赖它：
     * 这个字段关系到「token 会不会被复制进长期保留的审计表」，值得多一次 {@code indexOf}。
     * 实测差异：{@code MockHttpServletRequest("GET", "/api/gm/info?token=abc")}
     * 的 {@code getRequestURI()} 会**带着**查询串，用例正是靠这一点发现「只信容器」是不够的。
     */
    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "/";
        }
        int query = uri.indexOf('?');
        return query < 0 ? uri : uri.substring(0, query);
    }

    private void record(HttpServletRequest request, HttpServletResponse response,
                        long startMs, Throwable failure) {
        try {
            int status = response.getStatus();
            AuditOutcome outcome;
            String detail = null;
            if (failure != null) {
                // 见类注释：异常路径上容器会回 500，此时 response 里还是 200。
                status = status < 400 ? 500 : status;
                outcome = AuditOutcome.SERVER_ERROR;
                detail = failure.getClass().getName() + ": " + failure.getMessage();
            } else {
                outcome = AuditOutcome.classify(status);
            }
            int durationMs = (int) Math.min(Integer.MAX_VALUE, System.currentTimeMillis() - startMs);
            store.append(new AuditEntry(
                    System.currentTimeMillis(),
                    operatorName(),
                    request.getMethod(),
                    pathOf(request),
                    status,
                    outcome,
                    durationMs,
                    request.getRemoteAddr(),
                    request.getHeader("User-Agent"),
                    detail));
        } catch (RuntimeException auditError) {
            // 审计失败不能改变已经产生的响应（见类注释「失败不影响响应」）。
            log.warn("<GmAudit> 审计写入失败，本次请求未留痕 operator={} {} {} status={}",
                    operatorName(), request.getMethod(), request.getRequestURI(),
                    response.getStatus(), auditError);
        }
    }

    /**
     * 当前请求的操作员名。
     *
     * <p>匿名认证（未登录访问受保护资源时框架注入的 {@code AnonymousAuthenticationToken}）
     * 必须记成 {@link AuditEntry#ANONYMOUS}：它的 {@code isAuthenticated()} 也是 true，
     * 不单独判断就会把匿名访问者记成「一个叫 anonymousUser 的操作员」，
     * 之后按操作员统计会凭空多出一个账号。
     */
    private static String operatorName() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return AuditEntry.ANONYMOUS;
        }
        String name = authentication.getName();
        return (name == null || name.isBlank()) ? AuditEntry.ANONYMOUS : name;
    }
}
