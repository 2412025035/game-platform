package com.zyd.game.gameserver.id;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.Test;

import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.JdbcDb;
import com.zyd.game.jdbc.DriverManagerDataSource;

/**
 * {@link IdGeneratorProvider} 的显式注入与「同名只建一次」。
 *
 * <h2>为什么值得测</h2>
 * 发号器实例里有内存批次；同一个名字建两份会各自向库划号，表现为<b>号段浪费</b>
 * （不会重复发号，所以不会抛异常）。另外，资源库的来源现在由构造参数决定，
 * 这里确认它是<b>惰性</b>取的：不取号就不连库。
 */
public class IdGeneratorProviderTest {

    @Test
    public void sameNameBuildsOnlyOneGeneratorAndResolvesDbLazily() {
        AtomicInteger lookups = new AtomicInteger();
        Db resource = new JdbcDb("resource", new DriverManagerDataSource(
                "jdbc:mysql://127.0.0.1:3306/test", "u", "p"));
        IdGeneratorProvider provider = new IdGeneratorProvider(() -> {
            lookups.incrementAndGet();
            return resource;
        });

        assertEquals("构造 provider 时不应取库", 0, lookups.get());

        IdGenerator first = provider.getDbIdGenerator("account");
        IdGenerator again = provider.getDbIdGenerator("account");
        assertSame("同名只建一次（否则两份内存批次各自划号）", first, again);
        assertEquals("第一次取用时才解析库", 1, lookups.get());

        IdGenerator other = provider.getDbIdGenerator("other");
        assertNotSame(first, other);
        assertEquals(2, lookups.get());

        IdGenerator weighted = provider.getDbWeightedIdGenerator("user");
        assertSame(weighted, provider.getDbWeightedIdGenerator("user"));
        assertEquals(3, lookups.get());
    }
}
