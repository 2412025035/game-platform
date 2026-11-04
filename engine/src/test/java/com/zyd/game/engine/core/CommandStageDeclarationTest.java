package com.zyd.game.engine.core;
import com.zyd.game.engine.api.core.Command;
import com.zyd.game.engine.api.core.LifecycleStage;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/**
 * "每个命令必须显式声明自己的生命周期阶段"的守卫用例。
 * <h2>为什么需要它</h2>
 * {@link Command#stage()} 是抽象的，所以直接继承 {@code Command} 的新命令<b>编译期</b>就被
 * 逼着回答"我在哪个阶段"。但有一类漏网之鱼：继承 {@link ListCommand} 的命令
 * （例如 {@code TransportManager}、{@code ExtensionManager}）。{@code ListCommand} 给了
 * {@code stage()} 一个默认实现（{@link LifecycleStage#COMPOSITE}，意思是"我自身不占阶段"），
 * 于是子类<b>忘了覆盖也能编译通过</b>，后果是它被排到所有阶段之后启动 ——
 * 表现为"传输层在所有东西都起来之后才监听"，而链上其它命令的顺序看起来完全正常。
 * <p>
 * 所以这里扫源码，把"每个具体命令都声明了一个真实阶段"变成构建期能失败的约定。
 * <h2>为什么扫源码而不是扫 class</h2>
 * 同 {@code ActorPublicApiSurfaceTest}：源码扫描能发现"声明了但没被加载"的类型，
 * 也不依赖运行时的目录遍历方式；而"静默跳过"正是这条用例最该避免的失败方式。
 */
public class CommandStageDeclarationTest {

	/** 本模块源码根（surefire 的工作目录是模块根目录） */
	private static final String SOURCE_ROOT = "src/main/java/com/zyd/game/engine";

	/** 只取"第一处"类型声明，避免把内部类算进来 */
	private static final Pattern COMMAND_SUBCLASS = Pattern.compile(
			"(?m)^\\s*(?:(public|protected|private)\\s+)?(abstract\\s+)?(?:final\\s+)?class\\s+(\\w+)\\s+extends\\s+(Command|ListCommand)\\b");

	@Test
	public void everyConcreteCommandDeclaresItsOwnStage() throws IOException {
		List<File> sources = new ArrayList<File>();
		collect(new File(SOURCE_ROOT), sources);
		assertFalse("源码目录不存在或为空，用例已失效（工作目录=" + new File(".").getAbsolutePath() + "）",
				sources.isEmpty());

		List<String> missingDeclaration = new ArrayList<String>();
		List<String> declaredComposite = new ArrayList<String>();
		List<String> scanned = new ArrayList<String>();

		for (File source : sources) {
			String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
			Matcher matcher = COMMAND_SUBCLASS.matcher(text);
			while (matcher.find()) {
				String typeName = matcher.group(3);
				boolean isAbstract = matcher.group(2) != null;
				scanned.add(typeName);

				if (isAbstract || "ListCommand".equals(typeName)) {
					// 抽象基类不必自己占阶段（它们的子类会声明）；
					// ListCommand 就是"不占阶段"这个概念本身的定义处。
					continue;
				}
				if (!text.contains("LifecycleStage.")) {
					missingDeclaration.add(source.getName() + " -> " + typeName);
					continue;
				}
				if (text.contains("LifecycleStage.COMPOSITE")) {
					declaredComposite.add(source.getName() + " -> " + typeName);
				}
			}
		}

		// 用例自身的有效性检查：正则写错会导致"一个都没扫到"，于是下面两条断言空转通过
		assertTrue("没有扫到任何 Command 子类，说明正则或源码路径已失效。found=" + scanned,
				scanned.size() >= 10);

		assertEquals("以下具体命令没有声明 LifecycleStage（新增命令必须回答'我在哪个阶段'）："
						+ missingDeclaration,
				Collections.emptyList(), missingDeclaration);

		assertEquals("以下具体命令把自己声明成了 COMPOSITE。COMPOSITE 只表示"
						+ "'我是一条命令链，自身不占阶段'，普通命令用它会被排到所有阶段之后启动："
						+ declaredComposite,
				Collections.emptyList(), declaredComposite);
	}

	/**
	 * 反向守卫：{@link ListCommand} 的两个子类**必须**覆盖 {@code stage()}。
	 * <p>
	 * 上面那条用例是"源码里没写 COMPOSITE"，这条是"真的覆盖了方法"（反射验证）。
	 * 两者互补：前者能拦住"复制粘贴了 COMPOSITE"，后者能拦住"干脆没写"。
	 */
	@Test
	public void listCommandSubclassesOverrideStage() throws Exception {
		Class<?>[] nestedChainCommands = {
				Class.forName("com.zyd.game.engine.transport.TransportManager"),
				Class.forName("com.zyd.game.engine.extension.ExtensionManager")
		};

		for (Class<?> commandType : nestedChainCommands) {
			assertTrue(commandType.getSimpleName() + " 应当是 ListCommand 的子类",
					ListCommand.class.isAssignableFrom(commandType));
			assertNotNull(commandType.getMethod("stage"));
			assertEquals(commandType.getSimpleName() + " 必须自己声明阶段，不能沿用 ListCommand 的 COMPOSITE",
					commandType, commandType.getMethod("stage").getDeclaringClass());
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
			} else if (child.getName().endsWith(".java")) {
				out.add(child);
			}
		}
	}
}
