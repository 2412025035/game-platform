package com.zyd.game.engine.util;

import java.util.List;

import org.dom4j.Document;
import org.dom4j.DocumentException;
import org.dom4j.Element;
import org.dom4j.io.SAXReader;

/**
 * XML配置文件解析工具，基于dom4j提供元素查询和属性读取。
 */
class XmlHelper {

	public static List<Element> getElements(Element parent, String name) {
		return parent.elements(name);
	}

	public static List<Element> getElements(Element parent) {
		return parent.elements();
	}

	public static Element mergeXmlRoot(Element rootSrc, Element rootDst) {
		for (Object obj : rootSrc.elements()) {
			rootDst.add(((Element) obj).detach());
		}
		return rootDst;
	}

	public static Element loadXmlConfig(String fileName) {
		try {
			SAXReader reader = new SAXReader();
			Document document = reader.read(fileName);
			return document.getRootElement();
		} catch (DocumentException e) {
			throw new RuntimeException(String.format("<XmlHelper> load xml config error. fileName:%s", fileName), e);
		}
	}

}