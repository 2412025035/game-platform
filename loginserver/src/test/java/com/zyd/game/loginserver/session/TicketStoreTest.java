package com.zyd.game.loginserver.session;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.zyd.game.loginserver.testsupport.FakeRedisNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TicketStoreTest {

    private final FakeRedisNode redis = new FakeRedisNode();
    private final SessionTokens tokens = new SessionTokens();

    @Test
    void idCardTicketCanOnlyBeConsumedOnce() {
        IdCardTicketStore store = new IdCardTicketStore(redis, tokens, 300);
        String ticket = store.issue(100);

        assertEquals(Optional.of(100L), store.consume(ticket));
        assertTrue(store.consume(ticket).isEmpty());
    }

    @Test
    void concurrentConsumptionHasExactlyOneWinner() throws Exception {
        IdCardTicketStore store = new IdCardTicketStore(redis, tokens, 300);
        String ticket = store.issue(100);
        int threads = 16;
        ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor();
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Optional<Long>>> results = new ArrayList<>();
        for (int i = 0; i < threads; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return store.consume(ticket);
            }));
        }
        start.countDown();
        int winners = 0;
        for (Future<Optional<Long>> result : results) {
            if (result.get().isPresent()) {
                winners++;
            }
        }
        pool.shutdownNow();
        assertEquals(1, winners);
    }

    @Test
    void loginTicketIsReusableAndScopedToItsPurpose() {
        LoginTicketStore login = new LoginTicketStore(redis, tokens, 300);
        IdCardTicketStore idCard = new IdCardTicketStore(redis, tokens, 300);
        String ticket = login.issue(100);

        assertEquals(Optional.of(100L), login.find(ticket));
        assertEquals(Optional.of(100L), login.find(ticket));
        assertTrue(idCard.consume(ticket).isEmpty(), "不同用途的前缀不能互通");
    }

    @Test
    void reissueInvalidatesPreviousTicket() {
        LoginTicketStore store = new LoginTicketStore(redis, tokens, 300);
        String first = store.issue(100);
        String second = store.issue(100);

        assertTrue(store.find(first).isEmpty());
        assertEquals(Optional.of(100L), store.find(second));
    }
}
