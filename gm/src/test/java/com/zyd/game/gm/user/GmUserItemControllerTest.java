package com.zyd.game.gm.user;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

/**
 * 物品查询接口的三条结果：拿到 / 未配置 / 对端拒绝。
 *
 * <p>核心断言只有一句：<b>拿不到时不能返回空列表</b>。空列表在业务上表示
 * 「这个用户没有物品行」—— 把故障写进这个结论，运维会去查玩家数据而不是查网络。
 */
class GmUserItemControllerTest {

    @Test
    void returnsSnapshotWithSourceAndReadTime() {
        GmUserItemController controller = new GmUserItemController(userId -> new UserItemView(
                userId, "store", 1234L, null, null, null, null,
                List.of(new UserItemView.Row("currency", 1, 500L),
                        new UserItemView.Row("prop", 42, 3L))));

        UserItemView view = controller.items(7L);

        assertEquals(7L, view.userId());
        assertEquals("store", view.source(), "来源要透出去：readAtMs 才有意义");
        assertEquals(1234L, view.readAtMs());
        assertEquals(2, view.rows().size());
    }

    @Test
    void rejectsNonPositiveUserId() {
        GmUserItemController controller = new GmUserItemController(userId -> {
            throw new AssertionError("非法 userId 不该走到查询");
        });

        ResponseStatusException error = assertThrows(ResponseStatusException.class, () -> controller.items(0L));

        assertEquals(400, error.getStatusCode().value());
    }

    @Test
    void mapsUnavailableTo503WithReasonCode() {
        GmUserItemController controller = new GmUserItemController(userId -> {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_UNREACHABLE,
                    "连不上 127.0.0.1:16043", null);
        });

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> controller.items(7L));
        ResponseEntity<GmUserItemController.UserItemError> response = controller.unavailable(error);

        assertEquals(503, response.getStatusCode().value(), "依赖不可用是 503，不是 500");
        assertEquals(UserItemUnavailableException.REASON_UNREACHABLE, response.getBody().reason());
        assertTrue(response.getBody().message().contains("127.0.0.1"), "消息要指出连的是哪个地址");
    }

    @Test
    void notConfiguredIsItsOwnReason() {
        // 与「连不上」分开：一个是部署没写配置，一个是网络/对端问题，要修的东西不同。
        GmUserItemController controller = new GmUserItemController(userId -> {
            throw new UserItemUnavailableException(UserItemUnavailableException.REASON_NOT_CONFIGURED,
                    "未配置 gm.item.peer.host", null);
        });

        UserItemUnavailableException error = assertThrows(UserItemUnavailableException.class,
                () -> controller.items(7L));

        assertEquals(UserItemUnavailableException.REASON_NOT_CONFIGURED, error.reason());
    }
}
