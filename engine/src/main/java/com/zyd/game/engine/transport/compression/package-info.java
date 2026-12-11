/**
 * 帧压缩的端点配置（{@code transportEngines[].compression}）。
 *
 * <h2>定位</h2>
 * 引擎的<b>传输选项包</b>（对外导出），与 {@code transport.tls} / {@code transport.udp} /
 * {@code transport.kcp} 同一个层次：它只描述"某个端点的某一组配置"，不含任何实现。
 * 唯一的类型是 {@link com.zyd.game.engine.transport.compression.CompressionConfig}。
 *
 * <h2>为什么单独一个包，而不是放在 {@code transport} 根包</h2>
 * <b>依赖方向</b>：{@code config}（YAML 形状）需要引用本类型，而 {@code transport} 根包
 * 已经反过来依赖 {@code config}（`TransportManager` 读 {@code EngineConfigYaml}）。
 * 把本类型放进根包会形成 {@code config <-> transport} 的<b>双向边</b>，
 * {@code PackageStructureTest} 会直接失败（实测：新增后报"出现双向边未登记"）。
 * 放进子包后，边变成 {@code config -> transport.compression}，与 tls/udp/kcp 完全同构，
 * 依赖图不需要新增任何登记。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li><b>只管出站</b>：服务端永远能收压缩帧（入站解压在 {@code transport.CompressedEnvelope}）；
 *       本包只决定"要不要把响应压回去"；</li>
 *   <li><b>默认关闭</b>：{@code compression} 段不写 = 不压，线上字节与改造前逐字节一致；</li>
 *   <li><b>取值非法在启动期失败</b>：{@code level=10} 之类由 {@code CompressionConfig#validate()}
 *       在 {@code TransportManager} 建引擎之前抛出，错误消息点名是哪一项与合法区间。</li>
 * </ul>
 *
 * <p>
 * 完整设计（线格式、S1/S2/S3 上线顺序、解压炸弹防线）见
 * {@code game-platform/engine/docs/07-frame-compression.md}。
 */
package com.zyd.game.engine.transport.compression;
