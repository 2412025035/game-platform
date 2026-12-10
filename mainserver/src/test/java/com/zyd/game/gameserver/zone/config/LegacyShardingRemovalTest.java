package com.zyd.game.gameserver.zone.config;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import com.zyd.game.gameserver.zone.ZoneResource;

/**
 * <b>旧分片模型的删除结果</b>（Stage 5 A2，2026-12-02）：可复核、可执行。
 *
 * <h2>为什么把「已删除」写成断言</h2>
 * 清理最容易失效的方式不是改错，而是<b>悄悄长回来</b>：有人照着旧代码把
 * {@code getUserDbList()} / {@code getUserDbGroup()} 又加回去，或者把
 * {@code IdRange} 恢复成正式类型，而注释里那句「已删除」没有任何机制去核对。
 * 下一个人看到两个入口，不知道哪个是新的。
 *
 * <h2>为什么是反射而不是扫源码</h2>
 * 源码根依赖 {@code user.dir}（IDE 与 Maven 下不一致），扫源码的守卫在两种运行方式下结论会不同；
 * 反射问的是编译产物，与运行方式无关。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code ZoneResourceConfig.getUserDbList()} 加回去 →
 * {@link #legacyConfigEntriesStayRemoved()} 红；改回即绿。
 */
public class LegacyShardingRemovalTest {

    @Test
    public void legacyTypesAreGone() {
        assertClassMissing("com.zyd.game.gameserver.zone.config.IdRange",
                "IdRange 是旧分片模型（UserIdRanges 区间表）的类型，已删除；"
                        + "新模型按 userId 前缀解原始区号、玩家库走 UserDbRouteTable");
        assertClassMissing("com.zyd.game.gameserver.zone.config.UserIdRangeIndex",
                "UserIdRangeIndex 同样属于旧分片模型，已删除；userId → 单元走 ZoneTopologySnapshot#unitIdOfUser");
    }

    @Test
    public void legacyConfigEntriesStayRemoved() {
        assertMethodMissing(ZoneResourceConfig.class, "getUserDbList",
                "getUserDbList 是旧「正则猜库」的入口，已删除；全库列表走 UserDbRouteTable#userDbAliasesOfUnit");
        assertMethodMissing(ZoneResourceConfig.class, "getUserDbGroup",
                "getUserDbGroup 是过渡期的库组入口，已删除");
        assertMethodMissing(ZoneResourceConfig.class, "getUserIdRangeList",
                "getUserIdRangeList 是旧分片的诊断入口，已删除");
        assertMethodMissing(ZoneResource.class, "getUserDbList",
                "ZoneResource.getUserDbList 是 0 调用的死入口，已删除");
        assertMethodMissing(ZoneResource.class, "getUserDbGroup",
                "ZoneResource.getUserDbGroup 是 0 调用的死入口，已删除");
    }

    @Test
    public void newRoutingEntryPointsArePresent() throws Exception {
        assertNotNull("userId → 单元 的唯一入口必须存在",
                ZoneTopologySnapshot.class.getMethod("unitIdOfUser", long.class));
        assertNotNull("原始区号 → 玩家库别名 的唯一真源必须存在",
                UserDbRouteTable.class.getMethod("userDbAliasOfUser", long.class));
        assertNotNull("单元全库列表必须存在（与单人路由同源）",
                UserDbRouteTable.class.getMethod("userDbAliasesOfUnit", int.class));
    }

    private static void assertClassMissing(String className, String why) {
        try {
            Class.forName(className);
            fail(className + " 已删除；" + why);
        } catch (ClassNotFoundException expected) {
            // 期望路径
        }
    }

    private static void assertMethodMissing(Class<?> owner, String methodName, String why) {
        try {
            owner.getMethod(methodName);
            fail(owner.getSimpleName() + "." + methodName + " 已删除；" + why);
        } catch (NoSuchMethodException expected) {
            // 期望路径
        }
    }
}
