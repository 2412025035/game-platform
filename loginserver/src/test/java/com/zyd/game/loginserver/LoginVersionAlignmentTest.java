package com.zyd.game.loginserver;

import java.io.File;

import javax.xml.parsers.DocumentBuilderFactory;

import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

/**
 * 守卫：loginserver 的版本必须与 game-platform 父 pom 一致。
 *
 * <p>本模块引用 {@code com.zyd.game:data-support} / {@code misc} 时用的是自己的
 * {@code project.version}。两个版本号不一致时，构建报的是「找不到 com.zyd.game:misc:1.0.1」，
 * 看起来像仓库缺件，而不是版本不一致 —— 所以在这里提前红。
 */
class LoginVersionAlignmentTest {

    @Test
    void loginVersionMatchesPlatformVersion() throws Exception {
        String loginVersion = projectVersion(new File("pom.xml"));
        String platformVersion = projectVersion(new File("../pom.xml"));

        if (!loginVersion.equals(platformVersion)) {
            throw new AssertionError(
                    "loginserver 版本（" + loginVersion + "）必须等于 game-platform 父 pom 的版本（"
                            + platformVersion + "）");
        }
    }

    private static String projectVersion(File pom) throws Exception {
        if (!pom.isFile()) {
            throw new AssertionError("找不到 " + pom.getAbsolutePath()
                    + "；本用例假定 surefire 的工作目录是模块根目录");
        }
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document document = factory.newDocumentBuilder().parse(pom);
        Element project = document.getDocumentElement();
        for (Element child = firstElementChild(project); child != null; child = nextElementSibling(child)) {
            if ("version".equals(child.getNodeName())) {
                return child.getTextContent().trim();
            }
            if ("parent".equals(child.getNodeName())) {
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
