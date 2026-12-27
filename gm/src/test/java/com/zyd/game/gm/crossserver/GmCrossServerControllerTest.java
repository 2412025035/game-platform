package com.zyd.game.gm.crossserver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 控制器状态码口径：参数错 400、队列不存在 / 已空 404、Redis 故障 503。
 *
 * <p>把 Redis 故障映射成 503 而不是空列表，是为了避免运维看到「0 个队列」误判成线上没人排队。
 */
class GmCrossServerControllerTest {

    private static GmCrossServerController controller(GmCrossServerServiceTest.FakeReader reader) {
        return new GmCrossServerController(new GmCrossServerService(reader, 10, 10, () -> 10_000L));
    }

    @Test
    void queuesShouldReturnBoardAndMapRedisFailureToServiceUnavailable() {
        GmCrossServerServiceTest.FakeReader reader = new GmCrossServerServiceTest.FakeReader();
        reader.keys.add("match:g0:doudizhu:0");
        reader.queues.put("match:g0:doudizhu:0", List.of("1|11|0|9000|doudizhu"));

        GmCrossServerViews.QueueBoard board = controller(reader).queues();
        assertEquals(1, board.queueCount());

        reader.failOnScan = new IllegalStateException("redis down");
        ResponseStatusException e = assertThrows(ResponseStatusException.class, () -> controller(reader).queues());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatusCode());
    }

    @Test
    void entriesShouldMapMissingQueueToNotFoundAndBadKeyToBadRequest() {
        GmCrossServerServiceTest.FakeReader reader = new GmCrossServerServiceTest.FakeReader();
        GmCrossServerController controller = controller(reader);

        ResponseStatusException missing = assertThrows(ResponseStatusException.class,
                () -> controller.entries("match:g0:doudizhu:0", null));
        assertEquals(HttpStatus.NOT_FOUND, missing.getStatusCode());

        ResponseStatusException bad = assertThrows(ResponseStatusException.class,
                () -> controller.entries("session:abc", null));
        assertEquals(HttpStatus.BAD_REQUEST, bad.getStatusCode());

        reader.queues.put("match:g0:doudizhu:0", List.of("1|11|0|9000|doudizhu"));
        GmCrossServerViews.QueueDetail detail = controller.entries("match:g0:doudizhu:0", 5);
        assertEquals(1, detail.returned());
        assertEquals(1000L, detail.entries().get(0).waitMs());
    }

    @Test
    void entriesShouldMapRedisFailureToServiceUnavailable() {
        GmCrossServerServiceTest.FakeReader reader = new GmCrossServerServiceTest.FakeReader();
        reader.queues.put("match:g0:doudizhu:0", List.of("1|11|0|9000|doudizhu"));
        reader.failOnMembers = new IllegalStateException("redis timeout");

        ResponseStatusException e = assertThrows(ResponseStatusException.class,
                () -> controller(reader).entries("match:g0:doudizhu:0", null));
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatusCode());
    }

    @Test
    void configShouldFailFastWhenEnabledWithoutRedisAddress() {
        GmCrossServerConfig config = new GmCrossServerConfig();

        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> config.crossServerQueueReader(new GmCrossServerProperties(true, null, 10, 10)));
        assertEquals(true, missing.getMessage().contains("gm.crossserver.redis.host"));

        IllegalStateException noHost = assertThrows(IllegalStateException.class,
                () -> config.crossServerQueueReader(new GmCrossServerProperties(true,
                        new GmCrossServerProperties.Redis(" ", 6379, 0), 10, 10)));
        assertEquals(true, noHost.getMessage().contains("gm.crossserver.redis.host"));

        IllegalStateException badPort = assertThrows(IllegalStateException.class,
                () -> config.crossServerQueueReader(new GmCrossServerProperties(true,
                        new GmCrossServerProperties.Redis("127.0.0.1", 0, 0), 10, 10)));
        assertEquals(true, badPort.getMessage().contains("port"));
    }
}
