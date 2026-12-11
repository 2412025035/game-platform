package com.zyd.game.gm;

import java.io.File;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * 守卫：GM 的版本必须与 game-platform 父 pom 一致。
 *
 * <p><b>为什么需要它</b>：GM 不继承 game-platform 父 pom（理由见模块 pom 的注释），
 * 于是「自有模块版本由父层一处定义」这条约定在 GM 这里断了一环 —— GM 引用
 * {@code com.zyd.game:server-rpc} 等自有模块时用的是自己的 {@code project.version}。
 * 一旦两个版本号被改成不一样，构建报的是「找不到 com.zyd.game:server-rpc:1.0.1」，
 * 而错误点在依赖解析阶段，看起来像仓库缺件，不像版本不一致。
 *
 * <p><b>为什么读 pom 文本而不是读运行时版本</b>：这条约束是构建期的，
 * 应该在 {@code mvn test} 阶段就红，而不是等到有人启动进程才发现。
 *
 * <p><b>失效条件</b>：如果将来 GM 改成继承 game-platform 父 pom（那要先把日志依赖的版本
 * 冲突解决掉），这条用例就失去意义，应当删除而不是留着空转。
 */
class GmVersionAlignmentTest {

    @Test
    void gmVersionMatchesPlatformVersion() throws Exception {
        String gmVersion = projectVersion(new File("pom.xml"));
        String platformVersion = projectVersion(new File("../pom.xml"));

        if (!gmVersion.equals(platformVersion)) {
            throw new AssertionError(
                    "GM 版本（" + gmVersion + "）必须等于 game-platform 父 pom 的版本（" + platformVersion + "）；"
                            + "不一致时 GM 引用自有模块会解析到不存在的版本，报错像「仓库缺件」");
        }
    }

    private static String projectVersion(File pom) throws Exception {
        if (!pom.isFile()) {
            throw new AssertionError("找不到 " + pom.getAbsolutePath()
                    + "；本用例假定 surefire 的工作目录是模块根目录");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        // 关闭外部实体：pom 里没有 DTD，解析器不应去访问网络（离线构建时那会阻塞）。
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document = factory.newDocumentBuilder().parse(pom);
        Element project = document.getDocumentElement();
        for (Element child = firstElementChild(project); child != null; child = nextElementSibling(child)) {
            if ("version".equals(child.getNodeName())) {
                return child.getTextContent().trim();
            }
            if ("parent".equals(child.getNodeName())) {
                // parent 段里的 version 是父工程的版本；GM 的父是 Boot，跳过它继续找工程自身的 version。
                continue;
            }
        }
        throw new AssertionError(pom + " 里找不到工程自身的 version");
    }

    private static Element firstElementChild(Element parent) {
        for (org.w3c.dom.Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE) {
                return (Element) node;
            }
        }
        return null;
    }

    private static Element nextElementSibling(Element element) {
        for (org.w3c.dom.Node node = element.getNextSibling(); node != null; node = node.getNextSibling()) {
            if (node.getNodeType() == org.w3c.dom.Node.ELEMENT_NODE) {
                return (Element) node;
            }
        }
        return null;
    }
}
