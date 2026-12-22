package com.zyd.game.gm.user;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class GmItemConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(GmItemConfig.class);

    @Test
    void configuredPeerProvidesOneClientForAllThreeInterfaces() {
        runner.withPropertyValues("gm.item.peer.host=127.0.0.1", "gm.item.peer.port=12345")
                .run(context -> {
                    UserItemPreviewClient preview = context.getBeanProvider(UserItemPreviewClient.class)
                            .getIfAvailable();
                    assertInstanceOf(PeerUserItemClient.class, preview);
                    assertSame(preview, context.getBean(UserItemClient.class));
                    assertSame(preview, context.getBean(UserItemGrantClient.class));
                });
    }

    @Test
    void blankHostKeepsExplicitFailuresAndOptionalPreview() {
        runner.withPropertyValues("gm.item.peer.host=", "gm.item.peer.port=0")
                .run(context -> {
                    assertNull(context.getBeanProvider(UserItemPreviewClient.class).getIfAvailable());
                    UserItemClient query = context.getBean(UserItemClient.class);
                    UserItemGrantClient grant = context.getBean(UserItemGrantClient.class);
                    assertEquals(UserItemUnavailableException.REASON_NOT_CONFIGURED,
                            assertThrows(UserItemUnavailableException.class, () -> query.snapshot(1L)).reason());
                    assertEquals(UserItemUnavailableException.REASON_NOT_CONFIGURED,
                            assertThrows(UserItemUnavailableException.class,
                                    () -> grant.grant("cmd", 1L, "test", "op", List.of(), null)).reason());
                });
    }
}
