/**
 * <b>裸 UDP</b> 传输实现：一条 DatagramChannel 服务全部对端，会话按对端地址索引。
 *
 * <p>
 * <b>内容</b>：{@link com.zyd.game.engine.transport.udp.UdpNettyEngine}
 * （{@code transport.yaml} 里按类名配置的实现）、
 * {@link com.zyd.game.engine.transport.udp.UdpInboundHandler}（源地址 → 会话，然后复用统一的分帧与派发）、
 * {@code UdpSessionImpl} / {@code UdpSessionManager}、
 * {@link com.zyd.game.engine.transport.udp.UdpConfig}（{@code udp:} 块的 YAML 形状）。
 *
 * <p>
 * <b>与另外两个传输包的关键差别</b>（改之前先读，两条都是"改错了不报错"的类型）：
 * <ul>
 * <li><b>会话与 Channel 不是一对一</b>：关一个会话绝不能关 Channel（那会断掉同一端点上的
 * 所有玩家，现象是"随机掉线"）—— 所以 {@code UdpSessionImpl.closeTransport()} 返回一个
 * <b>已完成</b>的 future，什么都不做。会话回收靠空闲检测（与 TCP 同一套配置）。</li>
 * <li><b>一个数据报必须落在帧边界上，且不跨数据报累积</b>：出现半截帧 → <b>丢弃这个
 * 数据报 + 计数，不关会话</b>，<b>不能</b>像 TCP 那样等下一个数据报补齐
 * （裸 UDP 会丢包，丢一个数据报会让之后所有字节错位）。<b>"不关会话"是安全要求</b>：
 * 源地址可伪造，所以一条坏数据报不能成为关掉一条会话的依据（否则一条包就能踢掉任意玩家）。
 * 理由写在 {@code UdpInboundHandler} 的类注释里。</li>
 * </ul>
 *
 * <p>
 * <b>依赖方向</b>：{@code transport.udp -> transport}（基类 {@code AbstractTransportEngine}、
 * {@code NettyDatagramTransportEngine}、会话基类所在的 {@code session} 包）、
 * {@code -> engine-api}（常量与日志出口）、{@code -> 门面包}（{@code GameServerEngine}）。
 * 反向的 {@code transport -> transport.udp} 只有两处：{@code TransportEndpoint} 持有
 * {@code UdpConfig}（配置形状随端点走）、{@code TransportManager} 校验"udp 块只能配在 UDP 端点上"。
 * 与父包之间的双向边由结构守卫用例豁免（父包与子包）。
 *
 * <p>
 * <b>已知边界（别高估）</b>：无可靠性（不重传/不排序/无拥塞控制）、
 * <b>不抗源地址伪造</b>（会话由源地址决定，伪造源地址可以占会话表）、
 * 被拒绝的对端<b>每个数据报</b>都会重新走一次连接数/IP 名单检查（TCP 上同一个问题表现为
 * "每次重连一条"，频率低得多）。详见 {@code UdpSessionManager} 的类注释。
 */
package com.zyd.game.engine.transport.udp;
