package com.zyd.game.gm.crossserver;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 跨服匹配队列只读查询 REST（默认关闭：{@code gm.crossserver.enabled=false} 时整组路径 404）。
 *
 * <p><b>只读</b>：只提供 GET，不提供任何改队列 / 解散房间的写操作（写操作属 A6-3b，需先定管理面与产品语义）。
 * 权限沿用 {@code GET /api/** → GM_VIEWER}（只读角色即可查看，写角色自然也可见）。
 *
 * <p><b>状态码口径</b>：参数不合法 400；队列不存在 / 已空 404；Redis 查询失败 503（管理端依赖不可用，
 * 不是调用方参数问题，也不能让页面误以为队列为空）。
 */
@RestController
@RequestMapping("/api/gm/crossserver/match")
@ConditionalOnProperty(name = "gm.crossserver.enabled", havingValue = "true")
public class GmCrossServerController {

    private final GmCrossServerService service;

    public GmCrossServerController(GmCrossServerService service) {
        this.service = service;
    }

    /** 当前匹配队列列表（只读摘要）。 */
    @GetMapping("/queues")
    public GmCrossServerViews.QueueBoard queues() {
        try {
            return service.queues();
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    /** 某个队列的成员明细（按入队顺序）。 */
    @GetMapping("/queues/entries")
    public GmCrossServerViews.QueueDetail entries(@RequestParam("key") String key,
                                                  @RequestParam(value = "limit", required = false) Integer limit) {
        try {
            return service.entries(key, limit).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                    "匹配队列不存在或已为空：" + key));
        } catch (IllegalArgumentException e) {
            throw badRequest(e);
        } catch (ResponseStatusException e) {
            throw e;
        } catch (RuntimeException e) {
            throw unavailable(e);
        }
    }

    private static ResponseStatusException badRequest(IllegalArgumentException e) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
    }

    private static ResponseStatusException unavailable(RuntimeException e) {
        return new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "跨服匹配队列查询失败（检查 gm.crossserver.redis.* 与 Redis 可用性）：" + e.getMessage(), e);
    }
}
