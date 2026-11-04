package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

/**
 * {@link ActorRuntimeConfig} 的解析与校验用例。我按"每条校验配一条用例"来写，
 * <p>
 * 守的是"配置错误必须**启动期失败**"这条约定：这些类刻意不静默兜底，
 * 因为带着"以为配了其实没生效"的配置跑起来，排查成本远高于启动报错。
 * 所以每一条校验都配一条用例，把"它真的会失败"钉住 —— 只靠读代码很容易被后人改成"宽容一点"。
 * <p>
 * 我特意只测包内可见的 {@code parse}、不碰单例：单例只能加载 classpath 上那一份文件，
 * （单例只能加载 classpath 上那一份文件，那些校验规则就只剩"看代码"一种验证方式）。
 */
public class ActorRuntimeConfigTest {

	/** 必需节点齐全 + 可选的 Common 属性 + 额外的子节点。我把它做成模板，好让每条用例只改自己关心的那部分。 */
	private static String document(String commonAttrs, String extraChildren) {
		return body("<Common " + commonAttrs + "/>"
				+ "<Global maxConcurrentTasks=\"0\"/>"
				+ "<Sworn maxConcurrentTasks=\"0\"/>"
				+ extraChildren);
	}

	/** 只给根节点内容。我用它构造"缺必需节点"的用例：三个节点逐个去掉各测一遍。 */
	private static String body(String children) {
		return "<?xml version=\"1.0\" encoding=\"UTF-8\"?><ActorRuntimeConfig>"
				+ children
				+ "</ActorRuntimeConfig>";
	}

	private static InputStream stream(String xml) {
		return new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8));
	}

	/** 断言解析失败，并返回异常信息。我要求调用方核对报错内容：只断言"抛了"不够，还得说清缺什么。 */
	private static String expectParseFailure(String xml) throws Exception {
		try {
			ActorRuntimeConfig.parse(stream(xml));
			fail("这份配置应当解析失败，但解析成功了：" + xml);
			return null;
		} catch (IllegalStateException expected) {
			return String.valueOf(expected.getMessage());
		}
	}

	@Test
	public void parsesCommonValuesAndModuleOverrides() throws Exception {
		ActorRuntimeConfig config = ActorRuntimeConfig.parse(stream(document(
				"readyQueueCapacity=\"1234\" moduleMaxConcurrentTasks=\"9\" windowFactor=\"48\"",
				"<Module name=\"m_override\" maxConcurrentTasks=\"7\"/>")));

		assertEquals(1234, config.readyQueueCapacity());
		assertEquals(9, config.moduleMaxConcurrentTasks());
		assertEquals(48, config.windowFactor());

		assertEquals("按 <Module> 覆盖的模块必须取覆盖值",
				Integer.valueOf(7), config.modulePermitOverrides().get("m_override"));
		assertEquals("被覆盖的模块取覆盖值", 7, config.moduleMaxConcurrentTasks("m_override"));
		assertEquals("未覆盖的模块取 Common 默认值", 9, config.moduleMaxConcurrentTasks("m_other"));
	}

	@Test
	public void missingRequiredNodeFailsFast() throws Exception {
		 // 我逐个去掉必需节点，确认每一种缺失都会失败并点名是哪个节点
		// （只测一个的话，另外两个的校验可能被后人删掉而不被发现）
		String common = "<Common moduleMaxConcurrentTasks=\"9\"/>";
		String global = "<Global maxConcurrentTasks=\"0\"/>";
		String sworn = "<Sworn maxConcurrentTasks=\"0\"/>";

		assertFailsAndNames("Common", body(global + sworn));
		assertFailsAndNames("Global", body(common + sworn));
		assertFailsAndNames("Sworn", body(common + global));
	}

	private void assertFailsAndNames(String missingNode, String xml) throws Exception {
		String message = expectParseFailure(xml);
		assertNotNull("缺 " + missingNode + " 时应当抛异常", message);
		assertEquals("缺 " + missingNode + " 的报错必须点名是哪个节点，否则无从下手",
				true, message.contains(missingNode));
	}

	@Test
	public void moduleOverrideWithoutNameFailsFast() throws Exception {
		String message = expectParseFailure(document(
				"moduleMaxConcurrentTasks=\"9\"", "<Module maxConcurrentTasks=\"7\"/>"));
		assertEquals("报错必须点名缺 name 属性",
				true, message.contains("without name attribute"));
	}

	@Test
	public void moduleOverrideWithZeroPermitFailsFast() throws Exception {
		 // 额度 0 会让该模块的所有消息永久阻塞。我要求它在加载期就失败：静默停摆比报错难查得多。
		String message = expectParseFailure(document(
				"moduleMaxConcurrentTasks=\"9\"", "<Module name=\"m_zero\" maxConcurrentTasks=\"0\"/>"));
		assertEquals("报错必须解释 0 额度的后果", true, message.contains("永久阻塞"));
		assertEquals(true, message.contains("m_zero"));
	}

	@Test
	public void duplicateModuleOverrideFailsFast() throws Exception {
		String message = expectParseFailure(document(
				"moduleMaxConcurrentTasks=\"9\"",
				"<Module name=\"m_dup\" maxConcurrentTasks=\"3\"/><Module name=\"m_dup\" maxConcurrentTasks=\"4\"/>"));
		assertEquals("重复声明必须失败（否则谁生效取决于实现细节）",
				true, message.contains("Duplicate"));
		assertEquals(true, message.contains("m_dup"));
	}

	/**
	 * 单例从 classpath 加载。我加这条是为了同时验证"测试资源真的在 classpath 上"，
	 * 否则上面那些 parse 用例全绿、而真实启动路径仍然找不到配置文件。
	 */
	@Test
	public void singletonLoadsFromClasspath() {
		ActorRuntimeConfig config = ActorRuntimeConfig.getInstance();
		assertNotNull(config);
		assertEquals("测试资源里的覆盖值没被读到，说明 classpath 上的配置文件不对",
				Integer.valueOf(7), config.modulePermitOverrides().get("actor_test_override"));
	}
}