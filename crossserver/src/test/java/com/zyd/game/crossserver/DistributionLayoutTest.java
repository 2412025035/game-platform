package com.zyd.game.crossserver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/**
 * 发行布局守卫：脚本行尾、assembly 目录存在性、启动入口与配置路径。
 *
 * <p><b>为什么这些必须是用例而不是约定</b>（都是实测踩过的）：
 * <ul>
 *   <li>{@code .sh} 带 CRLF → Linux 报 {@code /bin/sh^M: bad interpreter}，而包、jar、权限位看起来全对；</li>
 *   <li>assembly 对不存在的 {@code <directory>} 是<b>静默跳过</b> → 包能打出来，只是少了脚本或配置；</li>
 *   <li>脚本里写错主类名 → 打包一切正常，运行期 {@code ClassNotFoundException}。</li>
 * </ul>
 * 这三条都不会在构建期报错，所以只能显式断言。
 */
public class DistributionLayoutTest {

    private static final Path MODULE = Path.of("").toAbsolutePath().normalize();

    private static final Path DIST = MODULE.resolve("src/main/dist");

    private static final Path ASSEMBLY = MODULE.resolve("src/main/assembly/assembly.xml");

    @Test
    public void linuxScriptMustUseLfOnly() throws IOException {
        byte[] bytes = Files.readAllBytes(DIST.resolve("crossserver.sh"));
        int carriageReturns = 0;
        for (byte b : bytes) {
            if (b == '\r') {
                carriageReturns++;
            }
        }
        assertEquals("crossserver.sh 必须只有 LF：CRLF 会让 Linux 报 bad interpreter", 0, carriageReturns);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue("脚本必须调用 bootstrap 主类", text.contains("com.zyd.game.crossserver.CrossServerBootstrap"));
        assertTrue("脚本必须用 exec 让 JVM 接管 PID（否则 SIGTERM 只会杀掉 sh）",
                text.contains("exec \"$JAVA\""));
    }

    @Test
    public void windowsScriptMustUseCrlf() throws IOException {
        byte[] bytes = Files.readAllBytes(DIST.resolve("crossserver.bat"));
        int lf = 0;
        int cr = 0;
        for (int i = 0; i < bytes.length; i++) {
            if (bytes[i] == '\r') {
                cr++;
                assertTrue("crossserver.bat 里出现孤立的 CR（第 " + i + " 字节）",
                        i + 1 < bytes.length && bytes[i + 1] == '\n');
            } else if (bytes[i] == '\n') {
                lf++;
                assertTrue("crossserver.bat 里出现孤立的 LF（第 " + i + " 字节）",
                        i > 0 && bytes[i - 1] == '\r');
            }
        }
        assertEquals("每一行都应是 CRLF", cr, lf);
        String text = new String(bytes, StandardCharsets.UTF_8);
        assertTrue(text.contains("com.zyd.game.crossserver.CrossServerBootstrap"));
    }

    @Test
    public void configTemplateShouldExistAndBeReadable() throws IOException {
        String text = Files.readString(DIST.resolve("config/crossserver.properties"), StandardCharsets.UTF_8);
        for (String key : new String[] {"nodeId", "purposes", "listenPort", "advertiseHost", "control.host",
                "control.port", "leaseTtlMs", "renewIntervalMs", "fenceLeadMs"}) {
            assertTrue("配置模板缺少键 " + key, text.contains(key + "="));
        }
        // 模板必须能被真实解析器接受（否则「按模板复制」就会启动失败）。
        CrossServerHostConfig parsed = CrossServerHostConfig.load(DIST.resolve("config/crossserver.properties"));
        assertEquals("cross-1", parsed.nodeId());
    }

    @Test
    public void assemblyDirectoriesMustExist() throws Exception {
        Document document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(ASSEMBLY.toFile());
        NodeList directories = document.getElementsByTagName("directory");
        assertTrue("assembly 里一条 fileSet 都没有，说明结构变了", directories.getLength() >= 4);

        int checked = 0;
        for (int i = 0; i < directories.getLength(); i++) {
            String value = ((Element) directories.item(i)).getTextContent().trim();
            if (value.startsWith("${")) {
                continue;
            }
            Path resolved = MODULE.resolve(value).normalize();
            if (!Files.exists(resolved)) {
                fail("assembly 的 <directory> 不存在：" + value + " → " + resolved
                        + "（assembly 对不存在的目录是静默跳过，包会缺内容）");
            }
            checked++;
        }
        assertTrue("至少应校验到脚本与配置两个目录，实际 " + checked, checked >= 2);
    }

    @Test
    public void assemblyMustShipScriptsAndConfig() throws IOException {
        String text = Files.readString(ASSEMBLY, StandardCharsets.UTF_8);
        assertTrue("assembly 必须包含 *.sh", text.contains("<include>*.sh</include>"));
        assertTrue("assembly 必须包含 *.bat", text.contains("<include>*.bat</include>"));
        assertTrue("assembly 必须带上 config 模板", text.contains("src/main/dist/config"));
        assertTrue("assembly 必须带许可证副本（AGPL-3.0 要求随分发提供）", text.contains("<include>LICENSE</include>"));
    }
}
