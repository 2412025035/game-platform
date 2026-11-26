package com.zyd.game.gm.user;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * 用户物品快照（只读）：{@code GET /api/gm/users/{userId}/items}。
 *
 * <p><b>它只做三件事</b>：校验 userId、问所有者、把「拿不到」翻译成 503。
 * 不做过滤、不做排序、不缓存 —— 那些都会产生「GM 显示的和玩家看到的不一样」
 * 的第二种真相来源。
 *
 * <p><b>失败一律 503，绝不给空列表</b>：空列表在业务上表示「这个用户没有物品行」。
 * 把超时、未配置、对端拒绝也写成空列表，是这个页面最典型的 bug ——
 * 运维看到「背包是空的」，会先怀疑玩家数据被清了，而不是先怀疑网络。
 * 原因码（{@code ITEM_PEER_NOT_CONFIGURED} / {@code ITEM_PEER_UNREACHABLE} /
 * {@code ITEM_PEER_REJECTED}）放在响应体里，让调用方能区分要修什么。
 *
 * <p><b>并发</b>：控制器无状态；客户端每次调用自建连接，可并发使用。
 */
@RestController
@RequestMapping("/api/gm/users")
public class GmUserItemController {

    private final UserItemClient client;

    public GmUserItemController(UserItemClient client) {
        this.client = client;
    }

    @GetMapping("/{userId}/items")
    public UserItemView items(@PathVariable("userId") long userId) {
        if (userId <= 0) {
            // 早拦：userId<=0 在库里永远查不到行，回空列表会被当成「这个玩家没物品」。
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "userId 必须为正：" + userId);
        }
        return client.snapshot(userId);
    }

    /**
     * 把「依赖不可用」翻译成 503，并带上机器可读的原因码。
     *
     * <p>用 503 而不是 500：这是依赖（游戏服/配置）不可用，不是 GM 自身出错。
     * 回 500 会让人去查 GM 的日志，而真正要修的东西在对端或配置里。
     */
    @ExceptionHandler(UserItemUnavailableException.class)
    public ResponseEntity<UserItemError> unavailable(UserItemUnavailableException e) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new UserItemError(e.reason(), e.getMessage()));
    }

    /**
     * 失败响应体。
     *
     * @param reason  机器可读原因码，见 {@link UserItemUnavailableException} 的常量
     * @param message 人读说明
     */
    public record UserItemError(String reason, String message) {
    }
}
