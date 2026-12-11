/**
 * KCP 协议核心的<b>移植层</b>（vendored code，不是引擎契约）。
 *
 * <h2>来源与许可</h2>
 * 本包的代码是 <a href="https://github.com/skywind3000/kcp">skywind3000/kcp</a> 的
 * Java 移植（上游提交 {@code b1a7a2101dcbb96017681a500d6b82bbe5a88766}，2026-10-17 取），
 * <b>MIT 许可</b>，版权归原作者 Lin Wei（skywind3000 at gmail.com）。完整许可文本见
 * {@code game-platform/THIRD-PARTY-LICENSES.md}。上游有新版本时要手动同步（没有依赖管理工具会替你更新）。
 *
 * <h2>为什么单独一个包、而且<b>不导出</b></h2>
 * <ul>
 *   <li><b>边界</b>：这是“第三方算法的移植”，不是本仓库设计的 API。它随时可能跟着上游变，
 *       所以不能出现在引擎的公开契约里 —— 消费方要 KCP 能力请用
 *       {@code com.zyd.game.engine.transport.kcp.KcpConnection}（那层是稳定门面）。</li>
 *   <li><b>不导出</b>：{@code module-info} 里没有 {@code exports} 本包，模块外看不见它。
 *       这条由 {@code PackageStructureTest} 守住（它允许 {@code .internal} 包不导出，
 *       但要求有 package-info 说明职责）。</li>
 * </ul>
 *
 * <h2>改这里的判据</h2>
 * ① 与上游逐函数对照，不要“顺手优化”（优化会引入与上游行为不一致的边角，而 KCP 的边角
 * 只在丢包/回绕时才暴露）；② 保留每个类头部的 MIT 声明；③ 改完必须跑
 * {@code KcpTest}（丢包/乱序/重传/分片/消息边界）。
 */
package com.zyd.game.engine.transport.kcp.internal;
