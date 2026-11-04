/**
 * 配置模型：YAML 配置的绑定结果，以及"哪些键被读过"的记账。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.config.EngineConfigYaml}（顶层配置，逐字段描述
 * YAML 长什么样）/ {@link com.zyd.game.engine.config.EngineConfig}（多文件加载 + 合并 + 绑定）/
 * {@link com.zyd.game.engine.config.EngineConfigFile}（<b>哪个文件拥有哪些顶层键</b>，
 * 2026-10-12 拆分配置时引入的唯一来源）/ {@link com.zyd.game.engine.config.IPListConfig} /
 * {@link com.zyd.game.engine.api.constants.ConfigConst} /
 * {@link com.zyd.game.engine.config.SystemPropertyKeys}。
 *
 * <p>
 * <b>为什么文件格式工具不在这里</b>：{@code XmlHelper} / {@code YamlHelper} /
 * {@code PathHelper} 已挪到 {@code util} —— 它们是 I/O 工具，不是配置模型。
 * 本包现在只描述"配置长什么样"。
 *
 * <p>
 * <b>子系统自己的那一段配置不在这里</b>：{@code MessageHandlerFactoryConfig} 归
 * {@code handler}、{@code ExtensionFactoryConfig} 归 {@code extension}（2026-10-12）。
 * 理由：这两个 POJO 的字段类型就是 {@code MessageHandler} / {@code EMessageHandler}，
 * 描述的是<b>子系统</b>；放在本包会让 {@code config} 反向认识 {@code handler}。
 * 现在的分工是：<b>{@code config} 只描述 YAML 形状（{@code EngineConfigYaml}），
 * 各子系统把属于自己的那一段转成运行期形状</b>（{@code XxxConfig.fromYaml(...)}）。
 *
 * <p>
 * <b>配置是怎么进来的（2026-10-12 起是 5 个文件）</b>：{@code engine.yaml} +
 * 每个子系统一个（{@code observer/transport/handler/extension}.yaml）；
 * 配置目录里的每个文件都可以被<b>工作区目录里的同名文件</b>按键覆盖，
 * 另有一层旧版 {@code workspace.yaml} 单文件覆盖（保留兼容、生效时告警）。
 * 层序与理由写在 {@link com.zyd.game.engine.config.EngineConfig} 的类注释；
 * 归属表见 {@link com.zyd.game.engine.config.EngineConfigFile}（守卫用例
 * {@code EngineConfigFileTest} 保证"每个字段都有归属"且"模板不串文件"）。
 *
 * <p>
 * <b>依赖方向是单向的</b>：{@code config -> core}（{@code EngineConfig} 是
 * {@link com.zyd.game.engine.api.core.Command}）、{@code -> util}、{@code -> log}，
 * 以及 {@code -> transport.tls}（2026-10-14 晚：{@code transportEngines[].tls} 那一段的
 * YAML 形状是 {@link com.zyd.game.engine.transport.tls.TlsConfig}，按"子系统自己的那一段
 * 归子系统"的既有做法放在那里，而不是在本包再定义一个同构 POJO —— 两份必然漂移）。
 * 过去的 {@code config <-> core} 与 {@code config <-> handler} 两条双向边已于 2026-10-12 断掉。
 *
 * <p>
 * <b>一条实用约定</b>：{@code YamlHelper} 会报告"配置文件里写了、但代码从没读过"的键 ——
 * 这类键是静默失效的配置项，改配置前值得看一眼那行日志。
 */
package com.zyd.game.engine.config;
