package com.zyd.game.actor.pool;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.Assert.*;

/**
 * 公开 API 边界冻结用例。我把导出包的 public 类型集合固定，好让"不小心漏成 public"在构建期失败。
 * <h2>为什么需要它</h2>
 * 本模块 50 个类分两处：对外 API 在 {@code com.zyd.game.actor.pool}，实现在
 * {@code com.zyd.game.actor.pool.internal}。两个包之间的边界<b>由 JPMS 强制</b>
 * （{@code module-info.java} 只导出前者；实测外部模块 import internal 包会得到
 * {@code error: package com.zyd.game.actor.pool.internal is not visible}）。
 * <p>
 * 但模块系统管不住<b>"导出包里的 public 类型集合"</b>：把一个内部类挪回导出包、
 * 或往导出包里新增一个 public 类型，模块系统都不会拦 —— 那是"公开面变大"，
 * 不是"读到了不该读的包"。所以这里仍要把导出包的 public 顶层类型集合<b>固定</b>：
 * 新增或删除一个 public 类型，必须显式改这份清单。
 * 于是"不小心漏成 public"会在构建期失败，并被要求<b>显式决定</b>：
 * 要么它确实是对外 API（加进清单，并同步写进 {@code package-info.java}），要么保持包内可见。
 * <h2>为什么扫源码而不是扫 class</h2>
 * 扫源码能发现"声明了但还没被任何代码加载"的类型（class 扫描在 jar 形态下还依赖目录遍历，
 * 在 surefire 里能用、换到别的运行方式就可能静默跳过 —— 而"静默跳过"正是这条用例最该避免的）。
 */
public class ActorPublicApiSurfaceTest {

	/** 本包源码目录。我按模块根目录写相对路径，因为 surefire 的工作目录就是模块根。 */
	private static final String SOURCE_DIR = "src/main/java/com/zyd/game/actor/pool";

	/** 顶层类型声明。我只取每个文件的第一处匹配：把内部类算进来会让这条守卫失去意义。 */
	private static final Pattern TOP_LEVEL_TYPE =
			Pattern.compile("(?m)^(public\\s+)?(final\\s+|abstract\\s+)?(class|interface|enum|record)\\s+(\\w+)");

	/**
	 * 冻结的公开 API 清单。我要求改它时一并回答"这个类型为什么必须对外可见"。
	 * <p>
	 * 改动这份清单时请一并回答两个问题：这个类型为什么必须对外可见？它属于
	 * {@code package-info.java} 里哪一组？答不上来就说明它应该是包内可见。
	 */
	private static final Set<String> FROZEN_PUBLIC_TYPES = Collections.unmodifiableSet(new TreeSet<String>(Arrays.asList(
			 // —— 业务 API：我把提交形态、入口模板、key 与档位归在这一组
			"ActorAction",
			"ActorFactory",
			"ActorKey",
			"ActorMailboxConfig",
			"ActorMailboxConfigResolver",
			"ActorMessage",
			"ActorPermitExpansion",
			"ActorPermitExpansionListener",
			"ActorPermitExpansionPolicy",
			"ActorQuery",
			"ActorLane",
			 // —— lane 的语义（可丢性）：下游新增 lane 时要显式写出，所以必须是对外类型
			"LanePolicy",
			"ActorScope",
			"ActorShutdownDisposition",
			"ActorSubmitRetry",
			"ActorTask",
			"ManagedActor",
			"ActorTypeEntry",
			"PassivationOutcome",
			"StatefulActorTypeEntry",
			 // —— 生命周期与触发策略：我按"actor 能不能被回收"归组
			"ActorIdleTimeoutPolicy",
			"ActorLifecyclePolicy",
			"ActorLifecyclePreset",
			"ActorRecycleTriggerPreset",
			"ActorSubjectOfflinePolicy",
			 // —— 运行时核心：关服门面是我在本模块新增的，单独列出来
			"ActorRuntimeControl",
			 // —— 配置与装配：我要求配置类只有一处来源
			"ActorRuntimeConfig",
			 // —— 观测出口：我只放只读的读数类型
			"ActorRecycleStats",
			"ActorRuntimeMonitor",
			"ActorRuntimeStats",
			"TypePermitStats",
			 // —— 日志出口：我让它成为底层包里唯一的日志门面
			"ActorLog")));

	@Test
	public void publicTypeSurfaceIsFrozen() throws IOException {
		File dir = new File(SOURCE_DIR);
		assertTrue("源码目录不存在，用例无法判定公开边界（工作目录="
						+ new File(".").getAbsolutePath() + "）：" + dir.getAbsolutePath(),
				dir.isDirectory());

		Set<String> actualPublic = new TreeSet<String>();
		Set<String> actualPackagePrivate = new TreeSet<String>();
		List<String> unparsable = new ArrayList<String>();

		File[] sources = dir.listFiles((d, name) -> name.endsWith(".java"));
		assertNotNull(sources);
		for (File source : sources) {
			String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
			Matcher matcher = TOP_LEVEL_TYPE.matcher(text);
			if (!matcher.find()) {
				 // package-info 没有类型声明属于预期；其余文件解析不出来我必须报出来，
				// 否则"没匹配到"会被当成"这个文件没有 public 类型"而放过真正的泄漏
				if (!"package-info.java".equals(source.getName())) {
					unparsable.add(source.getName());
				}
				continue;
			}
			if (matcher.group(1) != null) {
				actualPublic.add(matcher.group(4));
			} else {
				actualPackagePrivate.add(matcher.group(4));
			}
		}

		assertEquals("有源文件解析不出顶层类型声明，本用例的判定会漏掉它们",
				Collections.emptyList(), unparsable);

		Set<String> added = new TreeSet<String>(actualPublic);
		added.removeAll(FROZEN_PUBLIC_TYPES);
		Set<String> removed = new TreeSet<String>(FROZEN_PUBLIC_TYPES);
		removed.removeAll(actualPublic);

		assertEquals("出现了新的 public 顶层类型：" + added
						+ "。若是刻意对外暴露，请把它加进 FROZEN_PUBLIC_TYPES 与 package-info.java 的公开 API 清单；"
						+ "否则请去掉 public（本模块的公开面越小越好）。"
						+ "当前包内可见类型共 " + actualPackagePrivate.size() + " 个。",
				Collections.emptySet(), added);
		assertEquals("清单里的类型不再 public（若是刻意收窄，请从 FROZEN_PUBLIC_TYPES 移除）：" + removed,
				Collections.emptySet(), removed);
	}

	/** 兜底。我要求清单非空，否则上面两条断言会"因为期望也是空集"而假通过。 */
	@Test
	public void frozenListIsNotEmpty() {
		assertTrue("冻结清单为空，等于这条用例没有在守任何东西",
				FROZEN_PUBLIC_TYPES.size() > 20);
	}

	/**
	 * 模块描述符只导出对外包，且 internal 包确实装着实现。我加这条是因为 JPMS 挡不住"顺手加一行 exports"。
	 * <p>
	 * 为什么还要这条：JPMS 能挡住"外部读 internal 包"，但挡不住"顺手加一行
	 * {@code exports com.zyd.game.actor.pool.internal}" —— 那一行会让整个拆分白做，
	 * 而且构建、用例、外部消费方全都不会有任何反应。
	 * <p>
	 * 后半段（internal 里必须有类）同样必要：把内部类全挪回导出包也能让本用例的
	 * 前半段通过，但那时"模块内封装"已经不存在了。
	 */
	@Test
	public void moduleDescriptorExportsOnlyThePublicPackage() throws IOException {
		File moduleInfo = new File("src/main/java/module-info.java");
		assertTrue("找不到模块描述符（工作目录=" + new File(".").getAbsolutePath() + "）："
						+ moduleInfo.getAbsolutePath(),
				moduleInfo.isFile());
		String text = new String(Files.readAllBytes(moduleInfo.toPath()), StandardCharsets.UTF_8);

		assertTrue("module-info 必须导出 com.zyd.game.actor.pool", text.contains("exports com.zyd.game.actor.pool;"));
		assertFalse("module-info 不能导出 internal 包（那一行会让模块内封装失效）",
				text.contains("exports com.zyd.game.actor.pool.internal"));
		assertFalse("module-info 里不应出现 open module（那等于放弃强封装）",
				text.contains("open module"));

		File internalDir = new File("src/main/java/com/zyd/game/actor/pool/internal");
		assertTrue("internal 包不存在，说明拆分被回退了：" + internalDir.getAbsolutePath(),
				internalDir.isDirectory());
		File[] internalSources = internalDir.listFiles((d, name) -> name.endsWith(".java"));
		assertNotNull(internalSources);
		assertTrue("internal 包里没有源文件，说明内部实现被挪回导出包了", internalSources.length > 0);
	}

	/**
	 * 导出包的 {@code public} / {@code protected} 成员不得出现 internal 类型。我加这条，是因为那种错要等别人编译才暴露。
	 * <p>
	 * <b>为什么这条是拆包之后新增的风险</b>：internal 包不导出，所以一旦某个公开签名
	 * （返回值、参数、字段类型、泛型实参）用上了 internal 里的类型，<b>模块外的消费方就编译不过</b> ——
	 * 而本模块自己编译、用例、甚至模块内调用全都正常，症状会晚到"别人用的时候"才出现。
	 * <p>
	 * 判据是"按名字扫声明行"的<b>启发式</b>（不解析 Java 语法）：只看以 {@code public} /
	 * {@code protected} 开头、且不是注释的行。它可能漏报（跨行声明的类型名落在第二行），
	 * 但不会误报成"没问题" —— 漏报的那部分由 {@code moduleDescriptorExportsOnlyThePublicPackage}
	 * 与外部消费方的编译失败拦截。
	 */
	@Test
	public void exportedMembersMustNotExposeInternalTypes() throws IOException {
		File internalDir = new File("src/main/java/com/zyd/game/actor/pool/internal");
		File[] internalSources = internalDir.listFiles((d, name) -> name.endsWith(".java"));
		assertNotNull(internalSources);

		Set<String> internalNames = new TreeSet<String>();
		for (File source : internalSources) {
			String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
			Matcher matcher = TOP_LEVEL_TYPE.matcher(text);
			if (matcher.find()) {
				internalNames.add(matcher.group(4));
			}
		}
		assertTrue("internal 包解析不出类型名，本用例会假通过", !internalNames.isEmpty());

		List<String> offenders = new ArrayList<String>();
		File[] exportedSources = new File(SOURCE_DIR).listFiles((d, name) -> name.endsWith(".java"));
		assertNotNull(exportedSources);
		for (File source : exportedSources) {
			String text = new String(Files.readAllBytes(source.toPath()), StandardCharsets.UTF_8);
			for (String rawLine : text.split("\\R")) {
				String line = rawLine.trim();
				if (!line.startsWith("public ") && !line.startsWith("protected ")) {
					continue;
				}
				for (String internalName : internalNames) {
					if (Pattern.compile("\\b" + internalName + "\\b").matcher(line).find()) {
						offenders.add(source.getName() + ": " + line);
					}
				}
			}
		}

		assertEquals("导出包的公开成员里出现了 internal 包的类型 —— 模块外的消费方会直接编译失败"
						+ "（internal 不导出）。要么把该类型移回导出包，要么把公开签名换成导出包里的类型。",
				Collections.emptyList(), offenders);
	}
}