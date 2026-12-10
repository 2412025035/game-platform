package com.zyd.game.gameserver.zone.placement;

import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneUnit;
import com.zyd.game.gameserver.zone.config.ZoneUnitConfig;
import org.junit.Test;

import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * {@link ZoneScopeHandle} 的边界用例：交接后 {@link ZoneScopeHandle#resource()} 必须抛，
 * 且 {@link ZoneScopeHandle#close()} 幂等。
 * <p>
 * 守的是「切主后旧引用不可用」这条 —— 没有它，旧进程会继续读写已交给新主的单元，
 * 表现为两个进程双写同一份在线表/库。
 */
public class ZoneScopeHandleTest {

    private static ZoneUnit unit(int id) {
        ZoneUnitConfig config = new ZoneUnitConfig(id, "zone_db_" + id, "cache_redis1", null);
        return new ZoneUnit(config, zoneIds -> Collections.<Zone>emptyList());
    }

    @Test
    public void resourceIsUsableUntilCloseThenRejects() {
        ZoneUnit unit = unit(70);
        ZoneScopeHandle handle = new ZoneScopeHandle(70, unit);

        assertSame(unit, handle.resource());
        assertEquals(70, handle.unitId());

        handle.close();
        boolean rejected = false;
        try {
            handle.resource();
        } catch (IllegalStateException expected) {
            rejected = true;
            assertTrue("报错必须点名单元: " + expected.getMessage(), expected.getMessage().contains("70"));
        }
        assertTrue("交接后 resource() 必须抛 IllegalStateException", rejected);
    }

    @Test
    public void closeIsIdempotent() {
        ZoneUnit unit = unit(71);
        ZoneScopeHandle handle = new ZoneScopeHandle(71, unit);
        handle.close();
        handle.close();
        assertTrue(unit.isClosed());
    }
}
