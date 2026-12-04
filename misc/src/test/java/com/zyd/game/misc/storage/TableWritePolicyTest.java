package com.zyd.game.misc.storage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

/**
 * {@link TableWritePolicy} 与 {@link WriteModeGuard}：<b>模式与语义的绑定、重复登记、守卫的报错</b>。
 *
 * <p>这几条都是「不报错但会静默改变行为」的形状，所以每条都钉住。
 */
public class TableWritePolicyTest {

    @After
    public void tearDown() {
        TableWritePolicy.resetForTests();
    }

    @Test
    public void registerAndFind() {
        TableWritePolicy.register("user_item", WriteMode.SNAPSHOT, WriteSemantics.ABSOLUTE,
                1_000L, "高频、读走缓存");
        TableWritePolicy policy = TableWritePolicy.of("user_item");
        assertEquals(WriteMode.SNAPSHOT, policy.mode());
        assertEquals(WriteSemantics.ABSOLUTE, policy.semantics());
        assertEquals(1_000L, policy.maxStalenessMs());
        assertEquals(1, TableWritePolicy.all().size());
        assertFalse(TableWritePolicy.find("missing").isPresent());
    }

    @Test
    public void duplicateRegistrationFails() {
        TableWritePolicy.register("t", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 0L, "理由");
        try {
            TableWritePolicy.register("t", WriteMode.SNAPSHOT, WriteSemantics.ABSOLUTE, 1_000L, "理由2");
            fail("重复登记必须失败：否则哪份声明生效取决于顺序");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("已经登记过"));
        }
    }

    @Test
    public void immediateMustHaveZeroStaleness() {
        try {
            TableWritePolicy.register("t", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 5L, "理由");
            fail("立即写必须是 0 陈旧度");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("maxStalenessMs"));
        }
    }

    @Test
    public void snapshotMustBeAbsolute() {
        try {
            TableWritePolicy.register("t", WriteMode.SNAPSHOT, WriteSemantics.APPEND, 1_000L, "理由");
            fail("快照只能写绝对值");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("ABSOLUTE"));
        }
    }

    @Test
    public void appendOnlyMustBeAppend() {
        try {
            TableWritePolicy.register("t", WriteMode.APPEND_ONLY, WriteSemantics.ABSOLUTE, 1_000L, "理由");
            fail("只追加只能是 APPEND 语义");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("APPEND"));
        }
    }

    @Test
    public void reasonIsRequired() {
        try {
            TableWritePolicy.register("t", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 0L, " ");
            fail("没有理由的登记等于没登记");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("理由"));
        }
    }

    @Test
    public void tableNameMustNotCarrySchemaPrefix() {
        try {
            TableWritePolicy.register("user.user_item", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE,
                    0L, "理由");
            fail("表名不能带库名");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("点"));
        }
    }

    @Test
    public void registerIfAbsentIsIdempotentForTheSameDeclaration() {
        TableWritePolicy first = TableWritePolicy.registerIfAbsent("t", WriteMode.IMMEDIATE,
                WriteSemantics.ABSOLUTE, 0L, "理由");
        TableWritePolicy second = TableWritePolicy.registerIfAbsent("t", WriteMode.IMMEDIATE,
                WriteSemantics.ABSOLUTE, 0L, "理由");
        assertSame(first, second);
    }

    @Test
    public void registerIfAbsentRejectsADifferentDeclaration() {
        TableWritePolicy.registerIfAbsent("t", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 0L, "理由");
        try {
            TableWritePolicy.registerIfAbsent("t", WriteMode.SNAPSHOT, WriteSemantics.ABSOLUTE,
                    1_000L, "另一个理由");
            fail("同一张表出现两份不同声明必须当场报错");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("t"));
            assertTrue(expected.getMessage().contains("IMMEDIATE"));
            assertTrue(expected.getMessage().contains("SNAPSHOT"));
        }
    }

    @Test
    public void unknownTableFailsWithActionableMessage() {
        try {
            TableWritePolicy.of("missing");
            fail("没登记的表必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("没有登记写模式"));
        }
    }

    @Test
    public void guardRejectsWrongMode() {
        TableWritePolicy.register("t", WriteMode.IMMEDIATE, WriteSemantics.ABSOLUTE, 0L, "理由");
        try {
            WriteModeGuard.require("t", WriteMode.SNAPSHOT);
            fail("模式不符必须抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("IMMEDIATE"));
            assertTrue(expected.getMessage().contains("SNAPSHOT"));
        }
        WriteModeGuard.require("t", WriteMode.IMMEDIATE);
    }
}
