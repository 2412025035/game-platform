package com.zyd.game.windowbench.fleet;

import org.junit.Assume;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * 缺 JDBC 驱动时的<b>报错归属</b>：必须说"少了一个驱动 jar"，而不是"网络/密码有问题"。
 *
 * <h2>为什么专门守这一条</h2>
 * 本工程**不打包** MySQL 驱动（GPL-2.0 + FOSS 例外，见 {@code windowbench/pom.xml} 的
 * {@code mysql-driver} profile 注释）。于是"忘了放驱动"会变成一个<b>很常见</b>的场景，
 * 而 {@code DriverManager.getConnection} 在没有驱动时抛的是
 * {@code SQLException: No suitable driver found}，它会被
 * {@link ZoneResolver#findAll} 里那段"库在别的网段 / 需要 VPN / 密码已轮换"的 catch 包住 ——
 * 把"少一个 jar"说成"网络问题"。这两件事的处置完全不同，所以这里把它锁死。
 *
 * <p>
 * 本用例只在 classpath 上<b>没有</b> MySQL 驱动时才有意义；用
 * {@code mvn -Pmysql-driver} 跑时会自动跳过（{@link Assume}），而不是误报失败。
 */
public class ZoneResolverDriverTest {

    @Rule
    public final TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void missingDriverShouldBeReportedAsMissingDriver() throws Exception {
        Assume.assumeFalse("classpath 上已装 MySQL 驱动（-Pmysql-driver），本用例只在缺驱动时有意义",
                isMySqlDriverAvailable());

        Path config = writeWorkspaceConfig();
        ServerWorkspace workspace = ServerWorkspace.load(config);

        try {
            ZoneResolver.findAll(workspace);
            fail("没有驱动时必须失败，不能静默返回空列表");
        } catch (IllegalStateException expected) {
            String message = String.valueOf(expected.getMessage());
            assertTrue("要指出是缺 JDBC 驱动: " + message, message.contains("JDBC 驱动"));
            assertTrue("要给出自备驱动的办法: " + message, message.contains("lib/"));
            assertTrue("要给出绕开办法（显式指定 zone）: " + message, message.contains("zone"));
            // 反向断言：不能把这件事说成网络或密码问题 —— 那会把排查方向带偏。
            assertTrue("不该归因到网络/VPN: " + message,
                    !message.contains("需要 VPN") && !message.contains("密码已轮换"));
        }
    }

    private static boolean isMySqlDriverAvailable() {
        try {
            DriverManager.getDriver("jdbc:mysql://127.0.0.1:3306/probe");
            return true;
        } catch (SQLException noDriver) {
            return false;
        }
    }

    /**
     * 写一份最小的 {@code msWorkspaceConfig.xml}。
     * <p>
     * 刻意用 {@code Resource_CipherPwd=false} + 明文口令：本用例要走到的是"连库"这一步，
     * 口令解密已经在 {@code WorkspacePasswordCipherTest} 里单独验过，不该在这里重复。
     */
    private Path writeWorkspaceConfig() throws Exception {
        Path file = tmp.newFile("msWorkspaceConfig.xml").toPath();
        String xml = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<Root>\n"
                + "  <KeyValueBatch>\n"
                + "    <Host>127.0.0.1</Host>\n"
                + "    <TCPSeverPort>60201</TCPSeverPort>\n"
                + "    <Resource_URL>jdbc:mysql://127.0.0.1:3306/does_not_matter</Resource_URL>\n"
                + "    <Resource_User>probe</Resource_User>\n"
                + "    <Resource_Password>probe</Resource_Password>\n"
                + "    <Resource_CipherPwd>false</Resource_CipherPwd>\n"
                + "  </KeyValueBatch>\n"
                + "</Root>\n";
        Files.write(file, xml.getBytes(StandardCharsets.UTF_8));
        return file;
    }
}
