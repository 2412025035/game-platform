package com.zyd.game.gameserver.ops.ddl;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * {@link DdlInstance} 的口令保护与显示名。
 *
 * <h2>为什么这条必须有</h2>
 * 报告要落盘、日志要被人看到。只要有一个 {@code toString()} 带口令，口令就会进文件。
 * 本类的 {@code toString()} 与 {@link DdlInstance#displayName()} 是<b>唯一的</b>输出路径，
 * 所以把「不含口令」钉在这里，比在每个调用点记得脱敏可靠。
 *
 * <h2>敏感性（1:1）</h2>
 * 把 {@code toString()} 改成拼 {@code password} → {@link #toStringAndDisplayNameNeverContainThePassword()} 红。
 */
public class DdlInstanceTest {

    @Test
    public void displayNameIsHostPortOnly() {
        DdlInstance instance = DdlInstance.of(
                "jdbc:mysql://10.0.0.5:3306/?useSSL=false&allowPublicKeyRetrieval=true", "ddl", "s3cret");

        assertEquals("10.0.0.5:3306", instance.displayName());
    }

    @Test
    public void toStringAndDisplayNameNeverContainThePassword() {
        DdlInstance instance = DdlInstance.of("jdbc:mysql://db1:3306/", "ddl", "s3cret");

        assertFalse("toString 不能带口令", instance.toString().contains("s3cret"));
        assertFalse("displayName 不能带口令", instance.displayName().contains("s3cret"));
        assertTrue("但要看得出是哪个实例与账号：" + instance, instance.toString().contains("db1:3306"));
        assertTrue(instance.toString().contains("ddl"));
    }

    @Test
    public void urlWithoutHostPortFallsBackToPlaceholder() {
        DdlInstance instance = DdlInstance.of("jdbc:oracle:thin:@db1:1521:orcl", "ddl", "");
        assertEquals("取不到 host:port 时不要拼出整条 URL（可能带参数）", "<url>", instance.displayName());
    }

    @Test
    public void blankPasswordBecomesEmptyString() {
        DdlInstance instance = DdlInstance.of("jdbc:mysql://db1:3306/", "ddl", null);
        assertEquals("", instance.password());
    }
}
