package com.zyd.game.actor.pool;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

/**
 * 测试专用的配置入口桥（只在 {@code src/test} 里存在）。我加它是为了让用例拿到包内可见的 parse 与校验方法。
 * <h2>为什么需要它</h2>
 * {@link ActorRuntimeConfig#parse} 与两个 {@code validate*} 方法是<b>包内可见</b>的 —— 它们不是对外 API，
 * 见 {@code ActorPublicApiSurfaceTest} 的冻结清单。但最该覆盖它们的用例（窗口推导、按档位解析策略）
 * 同时要碰 {@code com.zyd.game.actor.internal} 里的 {@code ActorRuntimeFactory} / {@code ActorRuntime}：
 * 那些类型不导出，只有 {@code internal} 包内的测试才看得见。
 * <p>
 * 一个测试类只能声明一个 package，所以这两个包的能力在<b>单个用例</b>里凑不到一起。
 * <h2>为什么不是"把 parse 改成 public"</h2>
 * 那等于为了测试放宽生产可见性，而 {@code ActorPublicApiSurfaceTest} 的存在就是逼人显式决定公开面。
 * 所以这里放一个<b>测试侧</b>的薄桥：生产代码的可见性一字不动，测试拿得到它需要的入口。
 * <h2>边界</h2>
 * 无状态、不含断言、不做任何兜底 —— 抛出的异常与生产路径完全一致（{@code parse} 的
 * {@code throws Exception} 原样透传）。
 */
public final class ActorRuntimeConfigTestAccess {

	private ActorRuntimeConfigTestAccess() {
	}

	/**
	 * 解析一段配置 XML。我用与 {@link ActorRuntimeConfig#getInstance()} 完全相同的解析器，测的就是生产那条路径。
	 *
	 * @param xml 完整的 {@code <ActorRuntimeConfig>} 文档
	 * @throws Exception 解析失败时（缺节点、数值非法等），与生产加载期同一条路径
	 */
	public static ActorRuntimeConfig parse(String xml) throws Exception {
		return ActorRuntimeConfig.parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
	}

	/**
	 * 解析一段已编码的流。我保留这个重载，是为了让迁过来的用例不必改调用形状。
	 * <p>
	 * 保留这个重载是因为迁移过来的用例自己拼 {@code ByteArrayInputStream} —— 改签名会让
	 * 那批用例出现"看着对、编译不过"的噪声，而它们要验证的东西与流的来源无关。
	 */
	public static ActorRuntimeConfig parse(java.io.InputStream inputStream) throws Exception {
		return ActorRuntimeConfig.parse(inputStream);
	}

	/**
	 * 校验 {@code windowFactor}。我要求语义与加载期一致：非法值必须失败，不静默兜底。
	 */
	public static void validateWindowFactor(int windowFactor) {
		ActorRuntimeConfig.validateWindowFactor(windowFactor);
	}

	/**
	 * 校验 {@code minWindowFactor}。我让它与加载期同一条判据，避免两处各写一份。
	 */
	public static void validateMinWindowFactor(int minWindowFactor) {
		ActorRuntimeConfig.validateMinWindowFactor(minWindowFactor);
	}

	/**
	 * 校验 {@code sharedWorkerPoolSize}（<b>线程池版独有</b>），语义与加载期一致。
	 */
	public static void validateSharedWorkerPoolSize(int sharedWorkerPoolSize) {
		ActorRuntimeConfig.validateSharedWorkerPoolSize(sharedWorkerPoolSize);
	}

	/**
	 * 校验 {@code sharedWorkerQueueCapacity}（<b>线程池版独有</b>），语义与加载期一致。
	 */
	public static void validateSharedWorkerQueueCapacity(int sharedWorkerQueueCapacity) {
		ActorRuntimeConfig.validateSharedWorkerQueueCapacity(sharedWorkerQueueCapacity);
	}
}