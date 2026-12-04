package com.zyd.game.config.export;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertTrue;

/**
 * <b>发行包描述（{@code src/main/assembly/assembly.xml}）与包内资产的回归</b>。
 *
 * <h2>为什么需要它</h2>
 * maven-assembly 对「描述里指到一个不存在的目录」并不总是报错 —— 它可能只打一个少了内容的包，
 * 构建照样 SUCCESS。而使用方拿到包才会发现「双击没反应 / 少说明」。
 * 这类缺陷在源码树里完全看不出来（源码树跑的是另一条路径），所以用用例把「描述 ↔ 实际文件」
 * 对齐钉住。
 *
 * <h2>为什么还要求 src/main/dist/bin 不存在</h2>
 * 启动脚本只有<b>一份</b>：模块根的 {@code start-config-studio.ps1} 同时支持源码树与发行包两种
 * 布局（靠 {@code bin\} 的同级有没有 {@code lib\} 判断），由 assembly 拷进包里的 {@code bin\}。
 * 再抄一份到 {@code src/main/dist/bin} 就会漂移，而漂移的表现是「源码树能跑、发行包起不来」。
 */
public class DeployKitTest {

    private static final Path MODULE = Path.of("").toAbsolutePath();

    // 模块在 platform/tools/config-export 下（2026-12-02 下移），所以 platform 根是上两级；
    // assembly.xml 里的 <directory>../..</directory> 必须与这里指向同一处。
    private static final Path PLATFORM = MODULE.resolve("../..").normalize();

    @Test
    public void 描述里的启动脚本与目录都真实存在() throws IOException {
        Path descriptor = MODULE.resolve("src/main/assembly/assembly.xml");
        assertTrue("缺少发行包描述：" + descriptor, Files.isRegularFile(descriptor));
        String xml = Files.readString(descriptor, StandardCharsets.UTF_8);

        for (String name : List.of("start-config-studio.ps1", "start-config-studio.cmd")) {
            assertTrue("启动脚本不存在：" + MODULE.resolve(name), Files.isRegularFile(MODULE.resolve(name)));
            assertTrue("描述必须把启动脚本打进包里：" + name, xml.contains("<source>" + name + "</source>"));
        }
        assertTrue("描述必须把 src/main/dist 打进包里", xml.contains("src/main/dist"));
        assertTrue("包内说明缺失", Files.isRegularFile(MODULE.resolve("src/main/dist/README.md")));
        assertTrue("export 目录要有占位文件，否则压缩包里不会建出这个目录",
                Files.isRegularFile(MODULE.resolve("src/main/dist/export/README.md")));
    }

    @Test
    public void 描述里的许可文件在platform根存在() throws IOException {
        // 光检查 platform 根有这些文件还不够：assembly 指错一层时文件仍然存在，包却少内容。
        String xml = Files.readString(MODULE.resolve("src/main/assembly/assembly.xml"), StandardCharsets.UTF_8);
        assertTrue("assembly.xml 的许可目录必须指到 platform 根（../..）",
                xml.contains("<directory>../..</directory>"));
        for (String name : List.of("LICENSE", "NOTICE", "THIRD-PARTY-LICENSES.md", "COMMERCIAL-LICENSE.md")) {
            assertTrue("发行包必须随带许可/归属声明：" + name,
                    Files.isRegularFile(PLATFORM.resolve(name)));
        }
    }

    @Test
    public void 不要在dist里再放一份启动脚本() {
        assertTrue("启动脚本只保留模块根那一份（assembly 会拷进 bin\\）",
                !Files.exists(MODULE.resolve("src/main/dist/bin")));
    }
}
