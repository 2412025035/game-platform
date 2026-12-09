package com.zyd.game.gm.actorpermit;

import java.util.ArrayList;
import java.util.List;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import com.zyd.game.misc.observation.permit.PermitExpansionEvent;
import com.zyd.game.misc.observation.permit.PermitExpansionEventQuery;
import com.zyd.game.misc.observation.permit.PermitExpansionEventQueryStore;

import com.zyd.game.gm.actorpermit.GmActorPermitConfig.ExpansionPage;
import com.zyd.game.gm.actorpermit.GmActorPermitConfig.Row;

/**
 * 扩容记录查询：{@code GET /api/gm/actor-permits/expansions}。
 *
 * <p><b>只读</b>：本接口没有任何写方法 —— 扩容由游戏服按运行观测自动执行，
 * GM 改额度会让「人工值」与「自动值」两个写者互相覆盖（见 {@code package-info}）。
 *
 * <p><b>参数校验在服务端</b>：{@code limit} / 时间跨度都由 {@link PermitExpansionEventQuery#of}
 * 夹紧或拒绝，不信任前端传什么。越界参数回 {@code 400} 而不是 {@code 500} ——
 * 那是调用方输入问题，混成 500 会让人去查服务端日志找不存在的异常。
 *
 * <p><b>并发</b>：控制器无状态，查询走 {@link PermitExpansionEventQueryStore}（每次自借连接）。
 */
@RestController
@RequestMapping("/api/gm/actor-permits")
@ConditionalOnProperty(name = "gm.audit.enabled", havingValue = "true", matchIfMissing = true)
public class GmActorPermitController {

    private final PermitExpansionEventQueryStore store;

    public GmActorPermitController(PermitExpansionEventQueryStore store) {
        this.store = store;
    }

    /**
     * 查一页扩容记录（按时间倒序）。
     *
     * @param module 模块名过滤（可选）
     * @param fromMs 起始时刻（可选；不给则默认最近 24 小时）
     * @param toMs   结束时刻（可选）
     * @param limit  每页大小（可选；{@code <= 0} 用默认值，超过上限会被夹到上限）
     * @param offset 跳过多少行（可选；负数按 0）
     * @return 本页 + 是否还有下一页
     */
    @GetMapping("/expansions")
    public ExpansionPage list(
            @RequestParam(required = false) String module,
            @RequestParam(required = false) Long fromMs,
            @RequestParam(required = false) Long toMs,
            @RequestParam(required = false, defaultValue = "0") int limit,
            @RequestParam(required = false, defaultValue = "0") int offset) {

        PermitExpansionEventQuery query;
        try {
            query = PermitExpansionEventQuery.of(module,
                    fromMs == null ? 0L : fromMs,
                    toMs == null ? 0L : toMs,
                    limit, offset);
        } catch (IllegalArgumentException e) {
            // 400 而不是 500：这类错误全部来自调用方输入（见类注释）。
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
        }

        List<PermitExpansionEvent> events = store.find(query);
        List<Row> rows = new ArrayList<>(events.size());
        for (PermitExpansionEvent event : events) {
            rows.add(new Row(event.occurredAtMs(), event.nodeId(), event.module(), event.profile(),
                    event.fromPermit(), event.toPermit(), event.deniedInWindow(), event.maxPermits()));
        }
        return new ExpansionPage(rows, query.limit(), query.offset(), store.hasMore(query));
    }
}
