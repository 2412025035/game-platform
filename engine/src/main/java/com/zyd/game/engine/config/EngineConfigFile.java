package com.zyd.game.engine.config;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 配置文件的划分：<b>哪个文件拥有哪些顶层键</b>（2026-10-12 把单一 engine.yaml 拆分）。
 *
 * <p>
 * <b>为什么拆</b>：所有配置挤在一个文件里时，"这段配置属于哪个子系统"只存在于作者脑子里；
 * 拆分之后，读配置的人一眼能看出边界，改某个子系统也不必在大文件里翻。
 * 每个子系统一个文件，各自可以被<b>同名的工作区文件</b>覆盖
 * （见 {@link EngineConfig} 的加载顺序）。
 *
 * <p>
 * <b>本枚举是这张归属表的唯一来源</b>：{@link EngineConfig} 用它决定"要读哪几个文件"、
 * 并在键出现在<b>不属于它的文件</b>里时告警。
 * {@code EngineConfigFileTest} 守着两件事：
 * <ul>
 * <li>{@link EngineConfigYaml} 的每个字段都必须被<b>恰好一个</b>文件拥有 ——
 * 新增配置项时忘了登记归属，用例直接失败；</li>
 * <li>随包发布的 5 个模板文件里不得出现"别人的键"。</li>
 * </ul>
 *
 * <p>
 * <b>归属按顶层键划分，不递归到嵌套键</b>：例如 {@code session} 的
 * {@code idleKickoutTimeS} 不单独登记，它跟着 {@code session} 一起归
 * {@link #ENGINE}。理由：配置文件是按"一段"搬的，嵌套键单独归属只会让表变得难维护。
 *
 * <p>
 * <b>放错文件 = 启动失败</b>（2026-10-26 由"告警但生效"改，用户拍板：不再考虑旧部署的兼容）。
 * 加载时所有文件仍会被深合并（键集合两两不交，所以合并顺序不影响结果），
 * 但每个文件在合并<b>之前</b>会先校验"这些键是不是都归我"——
 * 把 {@code messageHandlerFactory} 写进 {@code engine.yaml} 会直接失败并指名
 * {@code handler.yaml}。判据：这张归属表是"读配置的人一眼看出边界"的唯一依据，
 * 允许放错就只剩文档里的约定，而下一个人照自己那份文件改，改的是另一份的内容。
 *
 * <p>
 * <b>并发约定</b>：枚举常量与它持有的键集合都是不可变静态状态，可安全并发读。
 */
public enum EngineConfigFile {

	/** 基础配置：网络、会话、打印、其它路径。这些键与"某个子系统"无关，留在主文件里。 */
	ENGINE("engine.yaml", "基础：网络 / 会话 / 打印 / 其它配置路径",
			"host",
			"tcpServerPort",
			"tcpInByteNumLimit",
			"tcpMaxConnLimitPerIP",
			"tcpTotalMaxConnLimit",
			"ioWorkerThreads",
			"shutdownDrainTimeoutMS",
			"enableXtPBResponseWithSeq",
			"ipWhiteFile",
			"ipBlockFile",
			"session",
			"print"),

	/** 服务端观察者（{@code observer} 子系统的类名）。 */
	OBSERVER("observer.yaml", "服务端观察者（生命周期扩展点）",
			"serverObserver"),

	/** 传输引擎列表（{@code transport} 子系统：每个端点一个引擎 + 端口）。 */
	TRANSPORT("transport.yaml", "传输引擎列表（TCP / WebSocket，可同时启用）",
			"transportEngines"),

	/** 消息处理器工厂（{@code handler} 子系统）与它用到的管理通道配置。 */
	HANDLER("handler.yaml", "消息处理器工厂（处理器表）+ 管理通道（admin）",
			"messageHandlerFactory",
			"admin"),

	/** 扩展工厂（{@code extension} 子系统）。 */
	EXTENSION("extension.yaml", "扩展工厂（扩展表 + 扩展观察者）",
			"extensionFactory");

	private final String fileName;
	private final String description;
	private final Set<String> keys;

	EngineConfigFile(String fileName, String description, String... keys) {
		this.fileName = fileName;
		this.description = description;
		this.keys = Collections.unmodifiableSet(new LinkedHashSet<String>(Arrays.asList(keys)));
	}

	/** 文件名（不含目录）。工作区覆盖用的也是这个名字。 */
	public String fileName() {
		return fileName;
	}

	/** 一句话说明这个文件管什么，用于日志与文档。 */
	public String description() {
		return description;
	}

	/** 本文件拥有的顶层键（不可变）。 */
	public Set<String> keys() {
		return keys;
	}

	/** 顶层键 → 归属文件；键不属于任何文件时返回 {@code null}（未知键，由绑定阶段告警）。 */
	public static EngineConfigFile ownerOf(String topLevelKey) {
		return OWNER_BY_KEY.get(topLevelKey);
	}

	private static final Map<String, EngineConfigFile> OWNER_BY_KEY = buildOwnerByKey();

	private static Map<String, EngineConfigFile> buildOwnerByKey() {
		Map<String, EngineConfigFile> owner = new LinkedHashMap<String, EngineConfigFile>();
		for (EngineConfigFile file : values()) {
			for (String key : file.keys) {
				EngineConfigFile previous = owner.put(key, file);
				if (previous != null) {
					// 表本身写错时立刻炸掉，而不是让"谁赢"取决于枚举顺序
					throw new IllegalStateException("配置键 " + key + " 被 " + previous + " 与 " + file + " 同时登记");
				}
			}
		}
		return Collections.unmodifiableMap(owner);
	}
}
