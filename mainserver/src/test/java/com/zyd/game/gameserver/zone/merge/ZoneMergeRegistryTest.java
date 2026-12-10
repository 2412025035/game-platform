package com.zyd.game.gameserver.zone.merge;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.Test;

/**
 * {@link ZoneMergeRegistry} 与 {@link ZoneMergePolicy} 的口径（纯逻辑）。
 *
 * <h2>为什么值得单独测</h2>
 * 合服是「源库整库删除」的一次性操作，注册表是唯一能拦住漏合的地方。
 * 三类失败都不会在运行期抛异常、只会让数据消失：
 * <ul>
 *   <li><b>库里有表但没登记</b>：这张表不会被搬运，源库随后被删 —— 数据永久丢失；</li>
 *   <li><b>同一张表登记了两次</b>：哪套规则生效取决于登记顺序；</li>
 *   <li><b>封印之后还能登记</b>：预检通过到合服开始之间新加的一行会漏合。</li>
 * </ul>
 *
 * <h2>敏感性（1:1）</h2>
 * 删掉 {@link ZoneMergeRegistry#validateAgainstTables} 里「未登记就记入 missing」的那一段 →
 * {@link #unregisteredTableBlocksMergeAndListsEveryMissingTable()} 与
 * {@link #emptyRegistryRejectsAnyTableButAcceptsNothingToCheck()} 红：
 * 此时预检对任何漏网的表都放行，合服会把没登记过的表连同源库一起删掉。
 */
public class ZoneMergeRegistryTest {

    @Test
    public void duplicateRegistrationIsRejected() {
        ZoneMergeRegistry registry = ZoneMergeRegistry.empty();
        registry.register(ZoneMergeParticipant.of("guild", ZoneMergePolicy.COPY_WITH_UNIQUE_RENAME, "公会"));

        try {
            registry.register(ZoneMergeParticipant.of("guild", ZoneMergePolicy.MERGE_KV_SUM, "重复登记"));
            fail("同一张表登记两次必须抛，否则谁生效取决于登记顺序");
        } catch (IllegalStateException expected) {
            assertTrue("消息要点明重复：" + expected.getMessage(), expected.getMessage().contains("登记了两次"));
            assertTrue("消息要带表名：" + expected.getMessage(), expected.getMessage().contains("guild"));
        }
        assertEquals("重复登记不能改变已有规则", 1, registry.size());
        assertEquals(ZoneMergePolicy.COPY_WITH_UNIQUE_RENAME, registry.participants().get(0).policy());
    }

    @Test
    public void registrationAfterSealIsRejected() {
        ZoneMergeRegistry registry = ZoneMergeRegistry.empty();
        registry.register(ZoneMergeParticipant.of("guild", ZoneMergePolicy.COPY_WITH_UNIQUE_RENAME, "公会"));
        registry.seal();
        registry.seal();

        assertTrue("重复 seal 必须幂等（启动链上可能多个模块各调一次）", registry.sealed());
        try {
            registry.register(ZoneMergeParticipant.of("arena", ZoneMergePolicy.SETTLE_AND_RESET, "竞技场"));
            fail("封印之后登记必须抛：预检通过到合服开始之间新加的表会漏合");
        } catch (IllegalStateException expected) {
            assertTrue("消息要点明封印：" + expected.getMessage(), expected.getMessage().contains("封印"));
            assertTrue("消息要带表名：" + expected.getMessage(), expected.getMessage().contains("arena"));
        }
        assertEquals("封印后登记不能生效", 1, registry.size());
        assertFalse("arena 不能出现在已登记列表里",
                registry.participants().stream().anyMatch(p -> "arena".equals(p.tableName())));
    }

    @Test
    public void unregisteredTableBlocksMergeAndListsEveryMissingTable() {
        ZoneMergeRegistry registry = defaults();

        try {
            registry.validateAgainstTables(Arrays.asList("c_zonecounter", "os_zoneobjectstorage", "guild", "arena"));
            fail("库里有表但没登记合服策略时必须抛 —— 否则合服会把这张表连同源库一起删掉");
        } catch (IllegalStateException expected) {
            String message = expected.getMessage();
            assertTrue("消息要报出漏网张数：" + message, message.contains("2 张"));
            assertTrue("漏网表要按字母序列全：arena 在 guild 前：" + message,
                    message.indexOf("arena") >= 0 && message.indexOf("arena") < message.indexOf("guild"));
            assertFalse("已登记的表不能出现在漏网清单里：" + message, message.contains("c_zonecounter"));
        }
    }

    @Test
    public void reconciliationIsCaseInsensitive() {
        ZoneMergeRegistry registry = defaults();

        // 外部工程的写法是 C_ZoneCounter；云 RDS 大小写敏感实例上这仍是同一张物理表（库建的是小写）
        registry.validateAgainstTables(Arrays.asList("C_ZoneCounter", "OS_ZoneObjectStorage"));
    }

    @Test
    public void registeredButAbsentTableIsAllowed() {
        ZoneMergeRegistry registry = defaults();

        // 反向不拦：新功能上线时表可能还没建，合服时跳过即可
        registry.validateAgainstTables(Collections.singletonList("c_zonecounter"));
    }

    @Test
    public void emptyRegistryRejectsAnyTableButAcceptsNothingToCheck() {
        ZoneMergeRegistry registry = ZoneMergeRegistry.empty();

        registry.validateAgainstTables(null);
        registry.validateAgainstTables(Collections.<String>emptyList());

        try {
            registry.validateAgainstTables(Arrays.asList("c_zonecounter"));
            fail("空注册表对任何真实表都必须报漏登记");
        } catch (IllegalStateException expected) {
            assertTrue("消息要带表名：" + expected.getMessage(), expected.getMessage().contains("c_zonecounter"));
        }
    }

    @Test
    public void paddedTableNameIsReportedAsMissingInsteadOfSilentlyTrimmed() {
        ZoneMergeRegistry registry = defaults();

        // 库里若真出现 " c_zonecounter"，它就是另一张表；trim 掉会被当成已登记，漏合被掩盖
        try {
            registry.validateAgainstTables(Collections.singletonList(" c_zonecounter"));
            fail("带首尾空白的真实表名不能被当成已登记的那张表");
        } catch (IllegalStateException expected) {
            assertTrue("消息要原样报出这个名字：" + expected.getMessage(),
                    expected.getMessage().contains(" c_zonecounter"));
        }
    }

    @Test
    public void invalidTableNamesAreRejectedAtRegistration() {
        assertRejected(null, "null 表名");
        assertRejected("", "空表名");
        assertRejected("   ", "全空白表名");
        assertRejected("C_ZoneCounter", "大写表名（云 RDS 敏感实例会当成另一张表）");
        assertRejected("C_zonecounter", "首字母大写");
        assertRejected("guild-items", "连字符");
        assertRejected("1guild", "数字开头");
        assertRejected(" guild", "前导空格（trim 掉会让报表与真实表名对不上）");
        assertRejected("guild ", "尾随空格");
        assertRejected("guild`", "反引号");
    }

    @Test
    public void participantRequiresPolicyAndReason() {
        try {
            ZoneMergeParticipant.of("guild", null, "公会");
            fail("policy 为 null 必须抛");
        } catch (NullPointerException expected) {
            assertTrue("消息要能定位：" + expected.getMessage(), expected.getMessage().contains("policy"));
        }
        try {
            ZoneMergeParticipant.of("guild", ZoneMergePolicy.MERGE_KV_SUM, "  ");
            fail("describe 为空白必须抛 —— 预检报表要靠它说明「为什么这么合」");
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要能定位：" + expected.getMessage(), expected.getMessage().contains("ZoneMergeParticipant"));
        }
    }

    @Test
    public void defaultsRegisterBothZoneTablesAndSeal() {
        ZoneMergeRegistry registry = ZoneMergeRegistry.withDefaults();

        assertTrue("默认登记必须已封印", registry.sealed());
        List<ZoneMergeParticipant> participants = registry.participants();
        assertEquals("默认登记现有的两张区服库表", 2, participants.size());
        assertEquals("c_zonecounter", participants.get(0).tableName());
        assertEquals(ZoneMergePolicy.MERGE_KV_SUM, participants.get(0).policy());
        assertEquals("os_zoneobjectstorage", participants.get(1).tableName());
        assertEquals(ZoneMergePolicy.MERGE_KV_KEEP_TARGET, participants.get(1).policy());
        for (ZoneMergeParticipant participant : participants) {
            assertFalse("说明不能为空：" + participant, participant.describe().isBlank());
        }
    }

    @Test
    public void policyClassificationMatchesTheDocumentedFourCategories() {
        assertTrue("单服键值四类", ZoneMergePolicy.MERGE_KV_KEEP_TARGET.isKeyValueMerge());
        assertTrue(ZoneMergePolicy.MERGE_KV_SUM.isKeyValueMerge());
        assertTrue(ZoneMergePolicy.MERGE_KV_MAX.isKeyValueMerge());
        assertTrue(ZoneMergePolicy.MERGE_KV_RESET.isKeyValueMerge());

        assertFalse("独立实体不是键值合并", ZoneMergePolicy.COPY_BY_GLOBAL_ID.isKeyValueMerge());
        assertFalse(ZoneMergePolicy.COPY_WITH_UNIQUE_RENAME.isKeyValueMerge());
        assertFalse("排他竞争要先结算，不能按键值合并", ZoneMergePolicy.SETTLE_AND_RESET.isKeyValueMerge());
        assertFalse("永久荣誉是原样并入", ZoneMergePolicy.KEEP_ORIGINAL_ZONE.isKeyValueMerge());
    }

    private static ZoneMergeRegistry defaults() {
        return ZoneMergeRegistry.withDefaults();
    }

    private static void assertRejected(String tableName, String why) {
        try {
            ZoneMergeRegistry.empty().register(
                    ZoneMergeParticipant.of(tableName, ZoneMergePolicy.COPY_BY_GLOBAL_ID, "测试"));
            fail("应当抛 IllegalArgumentException：" + why);
        } catch (IllegalArgumentException expected) {
            assertTrue("消息要能定位：" + expected.getMessage(), expected.getMessage().contains("ZoneMergeRegistry"));
        }
    }
}
