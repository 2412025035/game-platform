package com.zyd.game.actor.pool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

/**
 * 与 {@code actor-virtual} 的差异清单守卫（<b>可执行断言，不是文档里的一段散文</b>）。
 *
 * <h2>为什么需要它</h2>
 * 本模块与 {@code actor-virtual} 是同一套设计的两个执行载体：绝大多数类应当<b>逐字相同</b>
 * （只差包名），只有少数因为"mailbox 跑在平台线程池而不是虚拟线程上"必须不同。
 * <p>
 * 这件事**只写在 copilot-instructions 里必然漂移**：改了任一边不会有人顺手去改文档，
 * 而漂移的代价是"以为两边同步、其实早就分叉" —— 那种分叉在读代码时看不出来，
 * 只会在"为什么这个模块的行为和那个不一样"时暴露，而那时已经很难回溯是哪一次改的。
 * <p>
 * 所以这里把清单写成两张表（主源码 / 测试源码），并各断言三件事：
 * <ol>
 *   <li>文件集合一致（缺文件 / 多文件都要报，多出来的必须登记）；</li>
 *   <li>"归一化后仍不同"的文件集合**等于**清单里的键集合（新增分叉必须有人写下理由，
 *       已同步回去的登记必须删掉）；</li>
 *   <li>逐字相同的文件数**不少于**下限（防止把大批文件都声明成"有意分叉"）。</li>
 * </ol>
 *
 * <h2>归一化（为什么不是逐字节比较）</h2>
 * 两边的包名不同（{@code com.zyd.game.actor} vs {@code com.zyd.game.actor.pool}），
 * 所以先做三步替换再比：{@code .pool.internal} → {@code .internal}、{@code .pool} → 空、
 * {@code actor-pool/actor_runtime.xml} → {@code actor/actor_runtime.xml}。
 * 替换后仍不同，才算"实质差异"。
 *
 * <h2>失效条件</h2>
 * 其中一份被归档/删除时，本用例必须**明确失败并说明怎么处置**（而不是静默跳过）——
 * 见 {@link #siblingSourcesMustBePresent()}。
 */
public class ActorParityWithVirtualTest {

	/** 本模块主源码根（surefire 的工作目录是模块根）。 */
	private static final File SELF_MAIN = new File("src/main/java/com/zyd/game/actor/pool");

	/** 对端模块主源码根（{@code game-platform/actor-virtual}）。 */
	private static final File SIBLING_MAIN = new File("../actor-virtual/src/main/java/com/zyd/game/actor");

	/** 本模块测试源码根。 */
	private static final File SELF_TEST = new File("src/test/java/com/zyd/game/actor/pool");

	/** 对端模块测试源码根。 */
	private static final File SIBLING_TEST = new File("../actor-virtual/src/test/java/com/zyd/game/actor");

	/** 主源码：逐字相同的文件数下限（当前 51 − 9 = 42；取 40 留余量）。 */
	private static final int MIN_IDENTICAL_MAIN = 40;

	/** 测试源码：逐字相同的文件数下限（当前 34 − 3 = 31；取 29 留余量）。 */
	private static final int MIN_IDENTICAL_TEST = 29;

	/**
	 * 主源码里有意分叉的文件 → 理由。
	 * <p>
	 * 键是<b>相对源码根</b>的路径，值必须说清"为什么这一份不能与另一份相同"。
	 */
	private static final Map<String, String> MAIN_DIFFERENCES;

	/**
	 * 测试源码里有意分叉的文件 → 理由。
	 * <p>
	 * 与主源码不同的是：测试里还有一批"本模块独有的用例"（{@link #TEST_ONLY_IN_POOL}），
	 * 它们不是分叉，而是只在这边成立的守卫。
	 */
	private static final Map<String, String> TEST_DIFFERENCES;

	/** 只在 {@code actor-pool} 存在的测试文件 → 理由（对端没有对应文件，不算分叉）。 */
	private static final Map<String, String> TEST_ONLY_IN_POOL;

	/**
	 * 源码树里的<b>文档</b>（{@code .md}）：两边都有但内容不同 → 理由。
	 * <p>
	 * 为什么文档也要守：`actor-key-rules.md` 是同一份"规则正文"的两份拷贝，
	 * 它比代码更容易漂移（改代码时没人会顺手改文档）。而它又是"改代码前必读"的那份东西 ——
	 * 漂移的后果是有人照着过期的规则改代码。
	 */
	private static final Map<String, String> DOC_DIFFERENCES;

	/** 只在 {@code actor-virtual} 存在的文档 → 理由（对端刻意不复制）。 */
	private static final Map<String, String> DOC_ONLY_IN_VIRTUAL;

	static {
		Map<String, String> main = new LinkedHashMap<String, String>();
		main.put("internal/ActorControlPlane.java",
				"执行载体：这里是固定大小的共享平台线程池（有界队列 + CallerRunsPolicy），"
						+ "那边是全局虚拟线程执行器。这是两个模块存在的唯一理由。");
		main.put("internal/ActorRuntime.java",
				"dispatcher 线程上只跑一个时间片的保护：池满时 CallerRunsPolicy 会让 dispatcher 自己执行 mailbox，"
						+ "不限制的话单个热点 actor 会占住 dispatcher、饿死 ready 队列里的其它 actor。");
		main.put("internal/ActorRuntimeDefaults.java",
				"池相关常量（共享池大小 / 队列容量的默认值与下限）；虚拟线程版没有这些量。");
		main.put("internal/ActorRuntimeFactory.java",
				"窗口封顶：window = min(核数 × 倍数, sharedWorkerPoolSize)，被封顶时打 WARN；"
						+ "虚拟线程版的窗口不受平台线程数约束。");
		main.put("ActorRuntimeConfig.java",
				"线程池版独有两个配置键（Common.sharedWorkerPoolSize / sharedWorkerQueueCapacity）及其校验，"
						+ "配置文件路径也从 actor/actor_runtime.xml 变成 actor-pool/actor_runtime.xml。");
		main.put("ActorRuntimeConfigParser.java",
				"解析器随配置类一起拆分（2026-11-04）：线程池版在 parse 里多读并校验 "
						+ "Common.sharedWorkerPoolSize / sharedWorkerQueueCapacity（虚拟线程版没有平台线程池）；"
						+ "其余解析逻辑、默认值回退与校验逐字相同。");
		main.put("internal/ActorMailbox.java",
				"仅一处 javadoc 措辞：'执行线程是共享工作线程池的平台线程' vs '虚拟线程'。行为完全一致。");
		main.put("internal/ActorRuntimeObservability.java",
				"仅一处 javadoc 措辞：慢时间片告警不中断'执行线程' vs '虚拟线程'。行为完全一致。");
		main.put("package-info.java",
				"整份按线程池版重写：三条本模块独有规则（窗口封顶 / CallerRunsPolicy / 控制面 2 线程）必须写在入口文档里。");
		MAIN_DIFFERENCES = Collections.unmodifiableMap(main);

		Map<String, String> test = new LinkedHashMap<String, String>();
		test.put("ActorPublicApiSurfaceTest.java",
				"断言的目标是各自模块的 module-info 与包名（exports 的包不同），属于按模块改写，不是漂移。");
		test.put("ActorRuntimeConfigTestAccess.java",
				"本模块多两个桥方法（validateSharedWorkerPoolSize / validateSharedWorkerQueueCapacity），"
						+ "因为这两个键是线程池版独有的。");
		test.put("internal/ActorRuntimeWindowSizingTest.java",
				"本模块多测一条：窗口被 sharedWorkerPoolSize 封顶（含封顶时的 WARN 与 effective 值）。");
		test.put("internal/ActorThroughputBench.java",
				"基准的 --mode=vt 用的是各自模块的执行载体：虚拟线程版丢给 "
						+ "ActorControlPlane.VIRTUAL_THREAD_EXECUTOR（每任务一个虚拟线程），"
						+ "线程池版丢给 ActorControlPlane.mailboxExecutor()（共享平台线程池）。"
						+ "两者量的本来就是不同执行模型，不能也不该逐字相同；其余模式（direct/spread/single/manager）逻辑一致。");
		test.put("ActorRuntimeConfigUnknownKeyTest.java",
				"本模块多 2 条、其余逐条对应（11 → 13）：多的是 sharedWorkerPoolSize / "
						+ "sharedWorkerQueueCapacity 拼错这两条（虚拟线程版没有平台线程池，无此键）。"
						+ "白名单冻结表也各自冻结 —— 池版 Common 多那两个键。"
						+ "见 game-platform/actor-pool/copilot-instructions.md §五·一。");
		TEST_DIFFERENCES = Collections.unmodifiableMap(test);

		Map<String, String> onlyPool = new LinkedHashMap<String, String>();
		onlyPool.put("ActorParityWithVirtualTest.java", "本守卫自身：它比较两边，对端没有对应文件。");
		onlyPool.put("internal/ActorThreadPoolExecutionTest.java",
				"线程池版独有：池大小封顶窗口、CallerRunsPolicy 下不饿死其它 actor、"
						+ "sharedWorkerPoolSize / sharedWorkerQueueCapacity 的校验。");
		TEST_ONLY_IN_POOL = Collections.unmodifiableMap(onlyPool);

		Map<String, String> docs = new LinkedHashMap<String, String>();
		docs.put("actor-key-rules.md",
				"线程池版必须在正文之前先讲清三条本包独有规则（窗口被池大小封顶 / CallerRunsPolicy / 控制面 2 线程），"
						+ "并且把'工具脚本'与'容量测试工程'两行改成'本包未提供'（actor-window-tune.ps1 与 ActorWindowBench "
						+ "的口径建立在'窗口不占平台线程'上，不适用于本包）。其余正文应当保持一致。");
		DOC_DIFFERENCES = Collections.unmodifiableMap(docs);

		Map<String, String> onlyVirtual = new LinkedHashMap<String, String>();
		onlyVirtual.put("actor-stateful-design.md",
				"198KB 的设计正文，只保留在 actor-virtual：它是虚拟线程版的实测记录（窗口 1032、carrier 池等），"
						+ "线程池版刻意不复制（避免两份 198KB 的文档各自漂移），而是在 actor-key-rules.md 里指过来。");
		DOC_ONLY_IN_VIRTUAL = Collections.unmodifiableMap(onlyVirtual);
	}

	/**
	 * 对端必须存在，且能读到源码。
	 * <p>
	 * 为什么单独一条：如果哪天 {@code actor-virtual} 被归档或改名，其余断言会退化成
	 * "两边都是空集合 → 相等 → 绿"，那比没有守卫更糟（它会让人以为同步还在被检查）。
	 */
	@Test
	public void siblingSourcesMustBePresent() {
		assertDirectory(SELF_MAIN, "本模块主源码");
		assertDirectory(SELF_TEST, "本模块测试源码");
		assertDirectory(SIBLING_MAIN, "对端模块 actor-virtual 的主源码");
		assertDirectory(SIBLING_TEST, "对端模块 actor-virtual 的测试源码");
	}

	/** 主源码：文件集合一致、差异集合等于登记、逐字相同数达标。 */
	@Test
	public void mainSourcesMustMatch() {
		assertTreesMatch(SELF_MAIN, SIBLING_MAIN, MAIN_DIFFERENCES,
				Collections.<String, String>emptyMap(), MIN_IDENTICAL_MAIN, "主源码");
	}

	/** 测试源码：同上，另外允许一批"只在 pool 存在的用例"（必须登记理由）。 */
	@Test
	public void testSourcesMustMatch() {
		assertTreesMatch(SELF_TEST, SIBLING_TEST, TEST_DIFFERENCES,
				TEST_ONLY_IN_POOL, MIN_IDENTICAL_TEST, "测试源码");
	}

	/**
	 * 改名后的 parity：承载「类型段」语义的那批文件，归一化后必须逐字相同。
	 * <p>
	 * 这条是「只改 virtual 不改 pool」的敏感性用例：本期把 {@code ModuleActorEntry} 改名为
	 * {@code ActorTypeEntry}、{@code module} 段改名为 {@code actorType} 段 —— 如果只在一边改，
	 * 两个模块对同一个 actorId 的编码与类型解析就会分叉；而分叉在读代码时看不出来，
	 * 只会在「同一个 key 在两侧落到不同邮箱」时暴露。
	 */
	@Test
	public void parityMaintainedAfterRename() {
		String[] renamed = {
				"ActorKey.java",
				"ActorTypeEntry.java",
				"StatefulActorTypeEntry.java",
				"internal/TypeRegistry.java",
				"internal/TypePermitGate.java"
		};
		for (String relative : renamed) {
			File selfFile = new File(SELF_MAIN, relative);
			File siblingFile = new File(SIBLING_MAIN, relative);
			assertTrue("改名后本模块必须有 " + relative + "：" + selfFile.getAbsolutePath(), selfFile.isFile());
			assertTrue("改名后 actor-virtual 必须有 " + relative + "：" + siblingFile.getAbsolutePath(),
					siblingFile.isFile());
			try {
				assertEquals("改名必须两边同步：归一化后 " + relative + " 与 actor-virtual 不一致 —— "
								+ "只改一边等于两个模块对同一个 actor 用两套语义",
						normalize(read(siblingFile)), normalize(read(selfFile)));
			} catch (IOException e) {
				throw new AssertionError("读取失败：" + relative, e);
			}
		}
	}


	/**
	 * 源码树里的文档：两边都有的必须"要么一致、要么登记为有意不同"；只在一边的必须登记。
	 * <p>
	 * 这条不设"逐字相同数下限"：文档本来就该各自演进（正文大部分相同，但两侧都有本模块独有的段落），
	 * 强求下限只会逼人把文档写成一模一样，反而丢掉本模块的说明。
	 */
	@Test
	public void sourceTreeDocsMustBeRegistered() {
		Set<String> self = relativeFiles(SELF_MAIN, ".md");
		Set<String> sibling = relativeFiles(SIBLING_MAIN, ".md");
		assertFalse("两边都没有 .md，本用例会假通过", self.isEmpty() && sibling.isEmpty());

		Set<String> onlySelf = new TreeSet<String>(self);
		onlySelf.removeAll(sibling);
		Set<String> onlySibling = new TreeSet<String>(sibling);
		onlySibling.removeAll(self);
		assertEquals("本模块有、对端没有的文档（必须登记理由，或删掉）：" + onlySelf,
				Collections.<String>emptySet(), onlySelf);
		assertEquals("对端有、本模块没有的文档（必须登记在 DOC_ONLY_IN_VIRTUAL 里）：" + onlySibling,
				new TreeSet<String>(DOC_ONLY_IN_VIRTUAL.keySet()), onlySibling);
		assertTrue("DOC_ONLY_IN_VIRTUAL 的理由不能为空", allReasonsNonBlank(DOC_ONLY_IN_VIRTUAL));

		Set<String> actuallyDifferent = new TreeSet<String>();
		for (String relative : self) {
			if (!sibling.contains(relative)) {
				continue;
			}
			try {
				String selfText = normalize(read(new File(SELF_MAIN, relative)));
				String siblingText = normalize(read(new File(SIBLING_MAIN, relative)));
				if (!selfText.equals(siblingText)) {
					actuallyDifferent.add(relative);
				}
			} catch (IOException e) {
				throw new AssertionError("读取文档失败（" + relative + "）", e);
			}
		}

		Set<String> unregistered = new TreeSet<String>(actuallyDifferent);
		unregistered.removeAll(DOC_DIFFERENCES.keySet());
		Set<String> stale = new TreeSet<String>(DOC_DIFFERENCES.keySet());
		stale.removeAll(actuallyDifferent);
		assertEquals("这些文档已经与 actor-virtual 不同，但没有登记理由 —— "
						+ "要么同步回去，要么在 DOC_DIFFERENCES 里写清为什么必须不同：" + unregistered,
				Collections.<String>emptySet(), unregistered);
		assertEquals("登记为'有意不同'、实际已一致的文档 —— 请从 DOC_DIFFERENCES 里删掉：" + stale,
				Collections.<String>emptySet(), stale);
		assertTrue("DOC_DIFFERENCES 的理由不能为空", allReasonsNonBlank(DOC_DIFFERENCES));
	}

	// ------------------------------------------------------------------
	// 比较逻辑（主源码与测试源码共用一份，避免两套判据漂移）
	// ------------------------------------------------------------------

	private static void assertTreesMatch(File selfRoot, File siblingRoot,
	                                     Map<String, String> differences,
	                                     Map<String, String> onlyInPool,
	                                     int minIdentical, String label) {
		Set<String> self = relativeJavaFiles(selfRoot);
		Set<String> sibling = relativeJavaFiles(siblingRoot);
		assertFalse(label + "：两边都是空的，本用例会假通过", self.isEmpty());

		Set<String> missing = new TreeSet<String>(sibling);
		missing.removeAll(self);
		Set<String> extra = new TreeSet<String>(self);
		extra.removeAll(sibling);

		assertEquals(label + "：对端有、本模块没有的文件（多半是同步时漏拷）：" + missing,
				Collections.<String>emptySet(), missing);
		assertEquals(label + "：本模块有、对端没有的文件（必须登记在'仅 pool 存在'的清单里）：" + extra,
				new TreeSet<String>(onlyInPool.keySet()), extra);
		assertTrue(label + "：'仅 pool 存在'的理由不能为空", allReasonsNonBlank(onlyInPool));

		Set<String> actualDifferences = new TreeSet<String>();
		int identical = 0;
		for (String relative : self) {
			File siblingFile = new File(siblingRoot, relative);
			if (!siblingFile.isFile()) {
				continue;   // 缺失/多出由上一步报，这里不重复
			}
			try {
				String selfText = normalize(read(new File(selfRoot, relative)));
				String siblingText = normalize(read(siblingFile));
				if (selfText.equals(siblingText)) {
					identical++;
				} else {
					actualDifferences.add(relative);
				}
			} catch (IOException e) {
				throw new AssertionError(label + "：读取失败（" + relative + "）", e);
			}
		}

		Set<String> unregistered = new TreeSet<String>(actualDifferences);
		unregistered.removeAll(differences.keySet());
		Set<String> stale = new TreeSet<String>(differences.keySet());
		stale.removeAll(actualDifferences);

		assertEquals(label + "：这些文件与 actor-virtual 已经实质分叉，但没有登记理由 —— "
						+ "要么把它们同步回去，要么在清单里写清为什么必须不同：" + unregistered,
				Collections.<String>emptySet(), unregistered);
		assertEquals(label + "：清单里登记为'有意分叉'、实际已经一致的文件 —— 请从清单里删掉"
						+ "（留着会让后来的人按错误的差异量做判断）：" + stale,
				Collections.<String>emptySet(), stale);
		assertTrue(label + "：登记的理由不能为空（空理由等于没登记）", allReasonsNonBlank(differences));

		assertTrue(label + "：归一化后逐字相同的文件只有 " + identical + " 个，少于下限 " + minIdentical
						+ " —— 要么真的分叉了，要么有人把大批文件都声明成'有意分叉'把守卫做成了摆设",
				identical >= minIdentical);
	}

	private static void assertDirectory(File dir, String what) {
		assertTrue("找不到" + what + "目录（工作目录=" + new File(".").getAbsolutePath() + "）："
						+ dir.getAbsolutePath()
						+ "。若对端已被归档/改名，请同步修改本用例的路径与清单；"
						+ "若两份不再并存，则本用例应连同清单一起删除（不要让它静默跳过）。",
				dir.isDirectory());
	}

	/**
	 * 把"只有包名/资源路径不同"的差异抹平，只留实质差异。
	 * <p>
	 * 顺序很重要：先换更长的 {@code .pool.internal}，否则 {@code .pool} 那一步会先命中它
	 * （本项目实际踩过的坑：按前缀替换误伤了更长的类名）。
	 */
	private static String normalize(String text) {
		return text
				.replace("com.zyd.game.actor.pool.internal", "com.zyd.game.actor.internal")
				.replace("com.zyd.game.actor.pool", "com.zyd.game.actor")
				.replace("actor-pool/actor_runtime.xml", "actor/actor_runtime.xml");
	}

	private static Set<String> relativeJavaFiles(File root) {
		return relativeFiles(root, ".java");
	}

	private static Set<String> relativeFiles(File root, String extension) {
		Set<String> result = new TreeSet<String>();
		collect(root, root, result, extension);
		return result;
	}

	private static void collect(File root, File current, Set<String> out, String extension) {
		File[] children = current.listFiles();
		if (children == null) {
			return;
		}
		for (File child : children) {
			if (child.isDirectory()) {
				collect(root, child, out, extension);
			} else if (child.getName().endsWith(extension)) {
				String relative = child.getAbsolutePath().substring(root.getAbsolutePath().length() + 1);
				out.add(relative.replace(File.separatorChar, '/'));
			}
		}
	}

	private static String read(File file) throws IOException {
		return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
	}

	private static boolean allReasonsNonBlank(Map<String, String> reasons) {
		List<String> blank = new ArrayList<String>();
		for (Map.Entry<String, String> entry : reasons.entrySet()) {
			String reason = entry.getValue();
			if (reason == null || reason.trim().isEmpty()) {
				blank.add(entry.getKey());
			}
		}
		return blank.isEmpty();
	}
}
