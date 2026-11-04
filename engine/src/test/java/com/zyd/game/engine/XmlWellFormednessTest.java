package com.zyd.game.engine;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.Test;

/**
 * 守住"XML 注释里不能出现连续两个减号"这条仓库约定。
 * <p>
 * 为什么要专门写用例：XML 注释里出现 {@code --} 会让解析<b>直接失败</b>，
 * 但报错要等到构建/加载那一步才出现，而且解析器给的是偏移量而不是行号，定位很绕。
 * 实测踩过三次（{@code actor_runtime.xml}、{@code assembly.xml}，以及 2026-10-06 改
 * 编译目标时在 pom 注释里写命令行示例 {@code --release 21}）。
 * 这条用例把失败提前到测试阶段，并在消息里带上文件名与"常见原因"。
 * <p>
 * 覆盖面：本模块 {@code src/main/resources} 下所有 {@code .xml} + 本模块 {@code pom.xml}。
 * （各模块的 pom 由各自的用例守；Maven 自己也会解析 pom，但它的报错信息不如这里直白。）
 */
public class XmlWellFormednessTest {

    @Test
    public void moduleXmlFilesAreWellFormed() {
        List<File> xmlFiles = new ArrayList<>();
        collect(new File("src/main/resources"), xmlFiles);
        xmlFiles.add(new File("pom.xml"));

        // 用例自身的有效性检查：找不到文件说明路径写错了，否则这条用例会"永远通过"
        assertTrue("没有找到待校验的 XML 文件，用例已失效。found=" + xmlFiles, xmlFiles.size() >= 2);

        for (File xmlFile : xmlFiles) {
            parseOrFail(xmlFile);
        }
    }

    private static void collect(File dir, List<File> out) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        for (File child : children) {
            if (child.isDirectory()) {
                collect(child, out);
            } else if (child.getName().endsWith(".xml")) {
                out.add(child);
            }
        }
    }

    private static void parseOrFail(File xmlFile) {
        try {
            DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(xmlFile);
        } catch (Exception e) {
            fail("XML 解析失败: " + xmlFile.getPath()
                    + System.lineSeparator()
                    + "最常见原因：注释里出现了连续两个减号（写命令行示例时最容易踩）。"
                    + System.lineSeparator()
                    + "原始报错: " + e.getMessage());
        }
    }
}
