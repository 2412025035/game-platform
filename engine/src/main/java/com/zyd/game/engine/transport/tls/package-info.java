/**
 * 传输层 TLS：每个端点的证书配置与 {@code SslContext} 的构造。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.transport.tls.TlsConfig}
 * （{@code transport.yaml} 里 {@code transportEngines[].tls} 那一段的 YAML 形状）与
 * {@link com.zyd.game.engine.transport.tls.TlsContextFactory}
 * （把配置变成 Netty 的 {@code SslContext}，并把所有配置错误变成<b>启动期可见的失败</b>）。
 *
 * <p>
 * <b>加密默认关闭</b>：本包只在"端点显式写了 {@code tls} 块"时被用到 ——
 * 没写就是 {@code null}，那条端点跑明文（约定见 {@link com.zyd.game.engine.transport.tls.TlsConfig}
 * 的类注释）。{@code clientAuth} 默认 {@code none}，也就是默认<b>不做</b> mTLS。
 *
 * <p>
 * <b>为什么单独一个包</b>：TLS 的"配置 → 上下文"这一跳与具体传输协议无关
 * （TCP 与 WebSocket 用同一份实现，只有 ALPN 不同），而它与 {@code transport} 包里的
 * 引擎装配是两件事 —— 放在同一个包里会让"哪个类属于 TLS"需要逐个读才能回答。
 * 将来 UDP 端点复用同一份 {@code SslContext} 构造逻辑时也不必搬家。
 *
 * <p>
 * <b>依赖方向是单向的</b>：{@code transport.tls -> log}（失败与配置变更要可见）、
 * {@code -> netty-handler}（{@code SslContext} 在这里，本模块的 {@code pom.xml} 早已声明，
 * 不需要新依赖）。<b>本包不反向依赖 {@code transport}</b>：
 * {@link com.zyd.game.engine.transport.tls.TlsContextFactory#createIfEnabled} 收的是
 * {@link com.zyd.game.engine.transport.tls.TlsConfig} 与一个诊断用标签，
 * 而不是整个端点对象 —— 这样"TLS 层"不知道端点的存在。
 */
package com.zyd.game.engine.transport.tls;
