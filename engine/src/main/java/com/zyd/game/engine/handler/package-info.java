/**
 * 请求处理器的 SPI 与工厂：处理器接口、类型枚举、基类，以及按配置反射创建实例的工厂。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.handler.EMessageHandler}（类型枚举）/
 * {@link com.zyd.game.engine.handler.MessageHandlerFactory}（本身是
 * {@link com.zyd.game.engine.api.core.Command}）/
 * {@link com.zyd.game.engine.handler.MessageHandlerFactoryConfig}
 * （本子系统的运行期配置形状，2026-10-12 从 {@code config} 归位到这里）。
 * 处理器<b>接口与基类</b>（{@code MessageHandler} / {@code MessageHandlerBase} /
 * {@code MessageAsynHandler}）已搬到 {@code engine-api} 的 {@code api.handler} 包
 * （它们是协议实现方的扩展点，不该逼消费方带上运行时）。
 * 具体处理器按协议族分到子包：{@code handler.admin} / {@code handler.pingpong} / {@code handler.cmd}。
 *
 * <p>
 * <b>为什么工厂用反射</b>：处理器由 {@code engine.yaml} 的 {@code <MessageHandler>} 按类名
 * （{@code clazz}）配置，构造签名固定为 {@code (byte, boolean, GameServerEngine)}。
 * 配置能换实现，代价是"构造签名变了"只会在运行期暴露。
 *
 * <p>
 * <b>依赖方向是单向的</b>：{@code handler -> core}、{@code -> session}、{@code -> message}、
 * {@code -> util}、{@code -> log}、{@code -> 门面包}；
 * {@code <-> handler.admin|pingpong|xt}（父包与子包之间，属预期）。
 * 配置只读 {@code config} 的 {@code EngineConfigYaml.*Yaml}（YAML 形状），
 * 过去的 {@code config <-> handler} 双向边已于 2026-10-12 断掉。
 *
 * <p>
 * <b>边界</b>：{@code reload()} 是给管理命令用的运行时重载入口，已放宽为 {@code public}
 * （调用方 {@code AdminMessageHandler} 在子包）。处理器必须可重入地处理"资源被换掉"这件事。
 * <p>
 * <b>重载的结果必须回给 GM，而不是只进日志</b>（2026-11-20）：{@code reload()} 返回
 * {@link com.zyd.game.engine.handler.ResourceReloadReport}，命令按它决定
 * {@code SUCCESS} / {@code EXECUTE_FAIL}。过去它返回 {@code void}、应答恒为 {@code SUCCESS}，
 * 于是「协议资源全坏了」与「全部装上」在 GM 眼里一模一样。
 */
package com.zyd.game.engine.handler;
