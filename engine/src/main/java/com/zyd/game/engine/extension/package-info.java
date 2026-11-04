/**
 * 扩展机制（运行时侧）：{@code ExtensionManager} 的装配与反射创建、
 * {@code ExtensionFactoryConfig}（配置形状）、{@code DefaultExtensionObserver}。
 *
 * <p>
 * <b>契约侧已搬到 engine-api</b>：{@code Extension} 与 {@code ExtensionObserver}
 * 在 {@code com.zyd.game.engine.api.extension}；请求监听器的契约
 * （{@code CmdRequestType} / {@code CmdRequestListener} / {@code ListenCmdPbRequest} /
 * {@code CmdPbRequestListener}）在 {@code com.zyd.game.engine.api.extension.request[.pb]}。
 * 本包只留"装配与反射创建"这些依赖运行时的部分。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.extension.ExtensionManager}
 * （按配置里的类名反射创建并管理，本身是
 * {@link com.zyd.game.engine.api.core.Command}）、
 * {@link com.zyd.game.engine.extension.ExtensionFactoryConfig}
 * （本子系统的运行期配置形状，2026-10-12 从 {@code config} 归位到这里；同批删掉了它那个
 * <b>零调用点</b>的 dom4j XML 构造器 —— "两代配置类并存"只留下了 YAML 一条路径）、
 * {@link com.zyd.game.engine.extension.DefaultExtensionObserver}。
 *
 * <p>
 * <b>依赖方向</b>：{@code extension -> core}、{@code -> config}、{@code -> log}、
 * {@code -> session}、{@code -> message.cmd}、{@code -> 门面包}、
 * {@code -> api.extension}（契约）；
 * {@code extension <-> extension.request}（请求分发器注册进扩展，扩展回调分发器）。
 *
 * <p>
 * <b>边界</b>：扩展由<b>配置里的类名</b>反射创建，构造签名是约定的 ——
 * 类名写错时失败发生在启动期（构造/初始化）而不是编译期，报错里会带上 id 与类名。
 * 扩展的初始化顺序由 {@code ExtensionManager} 决定，扩展之间不要互相依赖初始化顺序。
 */
package com.zyd.game.engine.extension;
