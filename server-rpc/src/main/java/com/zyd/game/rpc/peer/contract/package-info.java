/**
 * <b>契约层：用 Java 接口定义协议</b>，需要远程调用的接口各自有一个<b>独立实现</b>。
 *
 * <p><b>为什么接口即协议</b>：两侧（调用方与服务端）共享同一个接口，编译器就能保证
 * 「参数个数 / 类型 / 返回类型」一致；而「操作名字符串 + 手写编解码」的方案里，名字拼错、
 * 参数顺序写反都只能到联调才发现。接口名下的每个方法对应一个操作名
 * （{@code 前缀 + "." + 方法名}，前缀来自 {@link com.zyd.game.rpc.peer.contract.PeerContract}）。
 *
 * <p><b>为什么「远程实现」要独立</b>：同一个接口有两份实现 ——
 * <ul>
 *   <li><b>服务端</b>：业务实现接口（纯业务，不认识网络）；</li>
 *   <li><b>调用方</b>：<b>另一份实现</b>（{@code PeerRemotes.remote(...)} 生成的代理，或手写的
 *       {@code XxxRemote implements Xxx}，后者用 {@link com.zyd.game.rpc.peer.contract.PeerCalls#call}）。
 *       把网络逻辑塞进业务类，会让「这段代码在本地跑还是在远端跑」从类型上看不出来 ——
 *       而这两件事的失败语义（本地调用不会超时、不会 UNAVAILABLE）完全不同。</li>
 * </ul>
 *
 * <p><b>分工</b>：
 * <ul>
 *   <li>{@link com.zyd.game.rpc.peer.contract.PeerMethodCodec}：一个方法的编解码（<b>线格式就是这段代码</b>）；</li>
 *   <li>{@link com.zyd.game.rpc.peer.contract.PeerBindings#bind}：服务端「接口实现 → 操作表」；</li>
 *   <li>{@link com.zyd.game.rpc.peer.contract.PeerRemotes#remote}：调用方「接口 → 远端实现」（代理，
 *       零样板；需要重试 / 缓存 / 指标时改手写 stub）；</li>
 *   <li>{@link com.zyd.game.rpc.peer.contract.PeerCalls#call}：手写 stub 用的「发一次 + 结论转异常」；</li>
 *   <li>{@link com.zyd.game.rpc.peer.contract.PeerContracts}：命名与校验（重载 / 静态 / default 方法一律拒绝）。</li>
 * </ul>
 *
 * <p><b>编解码不绑定实现</b>：protobuf（{@code .ds} + {@code DynamicMessage}）、轻量二进制、
 * 甚至纯 UTF-8 字符串，都只是 {@code PeerMethodCodec} 的一种实现 —— 契约层不替业务选格式，
 * 只要求「两侧用同一个 codec 类」。
 *
 * <p><b>并发</b>：本包的类型无状态；codec 与实现类由使用方保证线程安全。
 */
package com.zyd.game.rpc.peer.contract;
