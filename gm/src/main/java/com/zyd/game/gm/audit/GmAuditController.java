package com.zyd.game.gm.audit;

import java.util.List;
import java.util.Locale;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 审计查询：{@code GET /api/gm/audit}。
 *
 * <p><b>为什么先做它</b>：它是 GM 第一个「真的读业务数据」的接口 ——
 * 只读、有边界、有角色要求，能把「有权限的只读页面」这条路走通，
 * 而不需要等用户库存的查询 RPC。写完操作之前先把「谁做了什么」看得见。
 *
 * <p><b>参数校验在服务端</b>：{@code limit} / 时间跨度都由 {@link AuditQuery#of} 夹紧或拒绝，
 * 不信任前端传什么。越界参数回 {@code 400}（而不是 500）—— 这是调用方输入问题，
 * 混成 500 会让人去查服务端日志找不存在的异常。
 *
 * <p><b>审计关掉时本接口不存在</b>：{@code gm.audit.enabled=false} 时没有审计库，
 * 也就没有可查的东西。此时访问会得到 404 —— 那表示「这个部署没开审计」，
 * 不是「接口写错了」。这条依赖写在类上的 {@code @ConditionalOnProperty} 里，
 * 与审计写入用同一个条件，避免「能查到一张永远是空的表」这种误导。
 *
 * <p><b>并发</b>：控制器无状态，查询走 {@link AuditQueryStore}，由其保证线程安全。
 */
@RestController
@RequestMapping("/api/gm/audit")
@ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
public class GmAuditController {

    private final AuditQueryStore store;

    public GmAuditController(AuditQueryStore store) {
        this.store = store;
    }

    @GetMapping
    public AuditPage list(
            @RequestParam(required = false) String operator,
            @RequestParam(required = false) String outcome,
            @RequestParam(required = false) Long fromMs,
            @RequestParam(required = false) Long toMs,
            @RequestParam(required = false, defaultValue = "0") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {

        AuditQuery query;
        try {
            query = AuditQuery.of(operator, parseOutcome(outcome),
                    fromMs == null ? 0L : fromMs,
                    toMs == null ? 0L : toMs,
                    limit, offset);
        } catch (IllegalArgumentException e) {
            // 400 而不是 500：这类错误全部来自调用方输入，见类注释。
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        List<AuditEntry> rows = store.find(query);
        return new AuditPage(rows, query.limit(), query.offset(), rows.size() == query.limit());
    }

    /**
     * 解析结论过滤参数。
     *
     * <p>把可选值列进错误消息：看不到正确拼写的人会去猜（{@code ok}? {@code OK}?），
     * 而猜错的代价是一次 400 + 一次重启调试。大小写不敏感，允许前端按习惯传。
     */
    private static AuditOutcome parseOutcome(String outcome) {
        if (outcome == null || outcome.isBlank()) {
            return null;
        }
        try {
            return AuditOutcome.valueOf(outcome.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                    "未知 outcome：" + outcome + "；可选值 " + List.of(AuditOutcome.values()));
        }
    }
}
