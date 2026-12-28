package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.api.constants.ConfigConst;
import com.zyd.game.engine.api.exception.IllegalInByteNumException;
import com.zyd.game.engine.api.handler.MessageHandler;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.log.LogContext;
import com.zyd.game.engine.api.message.MessageTypes;
import com.zyd.game.engine.api.session.SessionCloseReason;
import com.zyd.game.engine.session.ISessionManager;
import com.zyd.game.engine.session.ProcessInflateBudget;
import com.zyd.game.engine.session.SessionImpl;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.SimpleChannelInboundHandler;

/**
 * 共享的入站消息处理器基类，处理粘包/分包、消息分发、Session生命周期等公共逻辑。
 * <p>
 * TCP 直接接收 ByteBuf，WebSocket 从 BinaryWebSocketFrame 提取 ByteBuf 后委托给此类。
 * <p>
 * 消息协议格式：[4字节消息总长度][1字节消息类型][消息体]
 * <p>
 * 处理流程：
 * <ol>
 *   <li>将Netty ByteBuf数据转存到会话的 InByteBuffer</li>
 *   <li>循环切分完整数据包（解决粘包/断包问题）</li>
 *   <li>根据消息类型byte查找对应的 {@link MessageHandler} 并分发</li>
 * </ol>
 * <p>
 * 子类需实现：
 * <ul>
 *   <li>{@link #getSession(Channel)} - 从Channel获取Session</li>
 *   <li>{@link #extractByteBuf(I)} - 从入站消息提取ByteBuf</li>
 *   <li>{@link #getSessionAttrKey()} - 获取Session的AttributeKey</li>
 * </ul>
 * <p>
 * 子类实现：{@code TcpInboundHandler}（TCP）与 {@code WebSocketBinaryFrameHandler}（WebSocket）。
 * 它们是包内可见类型，无法用 {@code @see} 链接，故以文本形式给出。
 * <p>
 * <b>UDP 不继承本类</b>（2026-10-14 晚）：本类的前提是"会话能由 Channel 反查"
 * （{@link #getSession(Channel)}），而 UDP 一条 DatagramChannel 服务全部对端、
 * 会话要由数据报的源地址决定，连"子连接"都没有。所以 UDP 有自己的处理器，
 * 但<b>复用本类的切帧与派发</b>（{@link #dispatchFramesOnly}）—— 分帧与派发只有一份实现。
 * <b>注意它用的是"不累积"那条入口</b>（2026-10-19 / D8）：UDP 上跨数据报累积既是错的
 * （丢一个数据报就让之后所有字节错位），也是危险的（伪造源地址能污染别人的累积器）。
 */
public abstract class AbstractInboundHandler<I> extends SimpleChannelInboundHandler<I> {

    protected final GameServerEngine server;
    protected final ISessionManager sessionManager;
    protected final String logTag;

    protected AbstractInboundHandler(GameServerEngine server, ISessionManager sessionManager, String logTag) {
        this.server = server;
        this.sessionManager = sessionManager;
        this.logTag = logTag;
    }

    /**
     * 从 Channel 中获取对应的 Session
     */
    protected abstract SessionImpl getSession(Channel channel);

    /**
     * 将入站消息转换为 ByteBuf（WebSocket 需要从 BinaryWebSocketFrame 中提取）
     */
    protected abstract ByteBuf extractByteBuf(I msg);

    @Override
    public void channelUnregistered(ChannelHandlerContext ctx) {
        SessionImpl sessionImpl = getSession(ctx.channel());
        if (sessionImpl != null) {
            sessionManager.closeSessionAsync(sessionImpl, SessionCloseReason.REMOTE_CLOSED, 0);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        EngineLogger.defaultLog.error(String.format("[%s] Exception occurred while handling connection. Disconnect from %s.",
                logTag, ctx.channel().remoteAddress()), cause);
        // 主动移除自身，以免再次触发 channelRead0 和 channelUnregistered
        ctx.pipeline().remove(this);
        SessionImpl sessionImpl = getSession(ctx.channel());
        if (sessionImpl != null) {
            ctx.channel().attr(getSessionAttrKey()).set(null);
            sessionManager.closeSessionAsync(sessionImpl, SessionCloseReason.READ_EXCEPTION, 0);
        }
    }

    /**
     * 获取存储 Session 的 AttributeKey
     */
    protected abstract io.netty.util.AttributeKey<SessionImpl> getSessionAttrKey();

    @Override
    protected void channelRead0(ChannelHandlerContext ctx, I msg) {
        ByteBuf byteBuf = extractByteBuf(msg);
        if (ctx != null && byteBuf != null && byteBuf.readableBytes() > 0) {
            SessionImpl sessionImpl = getSession(ctx.channel());
            if (sessionImpl == null) {
                return;
            }
            feedAndDispatch(server, sessionManager, logTag, sessionImpl, byteBuf);
        }
    }

    /**
     * 把一段入站字节喂进<b>该会话</b>的累积器，并派发其中所有<b>完整</b>的帧。
     *
     * <p>
     * <b>为什么是 static 且协议无关</b>（2026-10-14 晚加 UDP 时抽出）：分帧（粘包/断包）、
     * 长度前缀校验、trace 上下文、处理器查找与派发这套逻辑<b>必须只有一份</b> ——
     * 抄第二份的后果是"两条通道的行为与报错会各自漂移"，而这类漂移只在线上才暴露。
     * 它原本内联在 {@code channelRead0} 里，但那条路径要求"会话能由 Channel 反查"
     * （{@code getSession(ctx.channel())}），<b>UDP 不满足这个前提</b>：
     * 一条 DatagramChannel 服务全部对端，会话要由数据报的<b>源地址</b>决定。
     * 所以把"喂字节 + 派发"抽到这里，三条通道共用；"会话怎么找"仍留在各自的处理器里。
     *
     * <p>
     * <b>TCP / WebSocket 用本方法</b>：字节流可以断在任何位置，所以必须<b>跨消息累积</b>
     * （半个帧留在会话的 {@code InByteBuffer} 里等下一段）。<b>UDP 不用它</b> —— 用
     * {@link #dispatchFramesOnly}：裸 UDP 上"跨数据报累积"既是错的（丢一个数据报就让之后
     * 所有字节错位），也是危险的（伪造源地址可以把字节写入别人的累积器，见 D8）。
     *
     * @param server      运行时门面（取 {@code tcpInByteNumLimit} 与处理器表）
     * @param logTag      诊断标签
     * @param sessionImpl 这段字节所属的会话（累积器就在它身上，见 {@code SessionImpl.getInByteBuffer()}）
     * @param byteBuf     入站字节；本方法<b>不释放</b>它（{@code SimpleChannelInboundHandler} 的语义）
     * @return 累积器里<b>剩余</b>的字节数：{@code 0} = 这段字节正好落在帧边界上；
     *         {@code > 0} = 有一段"半截帧"还没凑齐。<b>UDP 靠这个返回值判断数据报是否帧对齐</b>
     *         （见 {@code transport.udp.UdpInboundHandler}）；TCP / WebSocket 忽略它
     *         （字节流本来就可以断在任何位置）。
     */
    public static int feedAndDispatch(GameServerEngine server, ISessionManager sessionManager, String logTag, SessionImpl sessionImpl,
            ByteBuf byteBuf) {
        MyByteBuffer inByteBuffer = sessionImpl.getInByteBuffer();
        if (inByteBuffer == null) {
            // 走到这里说明调用方把「数据报式」会话（UDP / KCP）交给了「累积式」入口。
            // 明确抛一条带定位的异常，而不是让它退化成一个 NPE（NPE 会被 exceptionCaught
            // 当成读异常关掉连接，现象是「连接无故断开」而没有线索）。
            throw new IllegalStateException("<" + logTag + "> 会话 " + sessionImpl.getSessionIdKey()
                    + " 没有会话级上行累积器（UDP/KCP 用 dispatchFramesOnly）：feedAndDispatch 只适用于 TCP/WebSocket。");
        }
        // 转存到各自的 InByteBuffer
        int freeSpace = inByteBuffer.capacity() - inByteBuffer.getWriterIndex();
        if (freeSpace < byteBuf.readableBytes()) {
            inByteBuffer.compact();
        }
        inByteBuffer.put(byteBuf);
        return dispatchFrames(server, sessionManager, logTag, sessionImpl, inByteBuffer);
    }

    /**
     * <b>不跨消息累积</b>：直接在这段字节上切帧并派发（<b>UDP 专用</b>，2026-10-19 / D8）。
     *
     * <p>
     * <b>为什么 UDP 不能复用 {@link #feedAndDispatch}</b>（这是本方法存在的全部理由）：
     * 那条路径把字节喂进<b>会话级</b>的持久累积器。而 UDP 会话由<b>源地址</b>决定、源地址可伪造 ——
     * 于是任何人都能把几个字节写入<b>别人</b>的累积器，受害者下一个合法数据报就会拼出一个
     * 半截帧/错位帧。旧实现的处置是"半截帧 → 关会话"，等于<b>一条坏数据报就能踢掉任意玩家</b>
     * （engine 文档 §二十·八，两条路径都能被触发）。
     * <p>
     * 改成"累积器就是数据报本身"之后：字节<b>不跨数据报留存</b>，污染不可能；"半截帧"只剩
     * "这个数据报自己不成帧"这一个含义，处置是<b>丢弃这个数据报</b>（调用方计数），
     * <b>不关会话</b> —— 因为坏字节已经随数据报一起消失了，会话本身没有任何残留状态。
     *
     * <p>
     * <b>零拷贝的部分与代价</b>：这里只把 {@code byteBuf} <b>wrap</b> 成
     * {@link MyByteBuffer}（不复制、不 retain），所以<b>返回之后不能再持有</b>那个 wrapper ——
     * {@code byteBuf} 的所有权仍在 Netty（{@code SimpleChannelInboundHandler} 在
     * {@code channelRead0} 返回后释放它）。切出来的每一条完整帧仍然<b>复制</b>一份
     * （{@code readRangeCopied}），与 TCP 路径一致 —— 因为处理器会把它交给 actor 线程，
     * 那时数据报早已释放。
     *
     * @param server      运行时门面（取 {@code tcpInByteNumLimit} 与处理器表）
     * @param logTag      诊断标签
     * @param sessionImpl 这个数据报所属的会话
     * @param byteBuf     数据报内容；<b>本方法不释放</b>它
     * @return 数据报里<b>剩下没能成帧</b>的字节数：{@code 0} = 正好落在帧边界上；
     *         {@code > 0} = 有半截帧（调用方应丢弃这个数据报 + 计数，<b>不要</b>关会话）。
     *         注意它<b>不</b>代表"等下一个数据报补齐"——UDP 上不存在这件事。
     * @throws com.zyd.game.engine.api.exception.IllegalInByteNumException
     *         长度前缀非法（{@code <=0} 或超过 {@code tcpInByteNumLimit}）：
     *         调用方同样按"丢弃这个数据报"处置，<b>不要</b>关会话
     */
    public static int dispatchFramesOnly(GameServerEngine server, ISessionManager sessionManager, String logTag, SessionImpl sessionImpl,
            ByteBuf byteBuf) {
        // wrap 而不是 put：本方法的核心语义就是"不跨数据报累积"。
        return dispatchFrames(server, sessionManager, logTag, sessionImpl, new MyByteBuffer(byteBuf));
    }

    /**
     * 切帧与派发的<b>唯一实现</b>：从 {@code inByteBuffer} 的当前读指针起，循环切出所有完整帧。
     * <p>
     * 两条入口共用它（{@link #feedAndDispatch} 用会话级累积器、{@link #dispatchFramesOnly}
     * 用数据报本身），所以"什么算一帧、长度非法怎么判、帧怎么交给处理器"只有一份。
     * <p>
     * 边界：长度前缀非法时<b>抛异常</b>而不返回剩余字节 —— "数据损坏"与"还没到齐"是两件事，
     * 混成一个返回值会让调用方无法区分（TCP 上损坏必关连接，UDP 上只丢这个数据报）。
     *
     * @return 剩余（未成帧）字节数
     */
    private static int dispatchFrames(GameServerEngine server, ISessionManager sessionManager, String logTag, SessionImpl sessionImpl,
            MyByteBuffer inByteBuffer) {
        int inByteNumLimit = server.getConfig().getTCPInByteNumLimit();
        // 切分成一个个数据包（粘包/断包问题）
        while (inByteBuffer.readableBytes() >= ConfigConst.MESSAGE_BYTE_NUM_SIZE) {
            inByteBuffer.markReaderIndex();
            int inByteNum = inByteBuffer.getInt();
            if (inByteNum <= 0 || inByteNum > inByteNumLimit) {
                throw new IllegalInByteNumException(String.format("[%s] in byte num:%d <=0 || >%d", logTag, inByteNum, inByteNumLimit));
            }
            if (inByteBuffer.readableBytes() >= inByteNum) {
                // 获得完整的一个数据包：池化堆缓冲（AbstractCmdPbRequest.array() 要求 hasArray()）。
                // 所有权移交 handler，失败/压缩分支必须显式 release()，否则是池泄漏。
                MyByteBuffer msgBytes = inByteBuffer.readRangePooled(inByteBuffer.buf().alloc(), inByteNum);
                processOneMessage(server, sessionManager, logTag, inByteNum, msgBytes, sessionImpl);
            } else {
                inByteBuffer.resetReaderIndex();
                break;
            }
        }
        return inByteBuffer.readableBytes();
    }

    /**
     * 是不是 CmdPb 族（类型 2 / 4）。
     * <p>
     * <b>只用来决定"要不要计入明文 CmdPb 计数"</b>：心跳（3）、admin（1）、认领帧（101/102）
     * 本来就不该压缩（短帧压完更大），把它们算进来会让灰度比例永久偏高。
     */
    private static boolean isCmdPbType(byte msgType) {
        return msgType == MessageTypes.EXTENSION_PROTOBUF_WITHOUT_SEQ
                || msgType == MessageTypes.EXTENSION_PROTOBUF_WITH_SEQ;
    }

    /**
     * 扣两道解压预算（<b>必须在 inflate 之前调用</b>）：先会话、后进程。
     *
     * <p>
     * <b>为什么是这个顺序</b>：会话被拒时<b>不应</b>消耗全局额度 —— 否则一个坏连接狂发压缩帧，
     * 能把进程额度吃光，让正常玩家的压缩帧一起被丢（把"单点攻击"放大成"全局故障"）。
     * 而先扣小的那个（8 MB/s 会话 vs 64 MB/s 进程）能更早短路。
     *
     * <p>
     * <b>两道各防什么</b>：会话预算是"单连接别把 EventLoop 占满"；
     * 进程预算是"开 N 个连接不能线性放大"（8 MB/s × 100 = 800 MB/s，而 inflate ≈ 1 GB/s）。
     * 缺任何一道，另一道都能被绕开。
     *
     * @return {@code true} = 两道都放行；{@code false} = 已丢帧（调用方负责释放原始帧）
     */
    private static boolean chargeInflateBudget(int declared, SessionImpl session, String logTag, int inByteNum) {
        if (!session.tryChargeInflate(declared)) {
            EngineLogger.defaultLog.warn("<{}> 压缩帧超出本会话解压预算（{} 字节/秒），已丢帧未关会话：{}",
                    logTag, SessionImpl.INFLATE_BUDGET_BYTES_PER_SECOND, session);
            return false;
        }
        if (!ProcessInflateBudget.tryAcquire(declared)) {
            EngineLogger.defaultLog.warn("<{}> 压缩帧超出进程解压预算（{} 字节/秒，当前窗口已用 {}），"
                            + "已丢帧未关会话：{}", logTag,
                    ProcessInflateBudget.bytesPerSecond(), ProcessInflateBudget.bytesInCurrentWindow(), session);
            return false;
        }
        return true;
    }

    private static void processOneMessage(GameServerEngine server, ISessionManager sessionManager, String logTag, int inByteNum,
            MyByteBuffer msgBytes, SessionImpl sessionImpl) {
        sessionImpl.updateLatestRqstTimeNS();
        byte msgType = msgBytes.get();
        // 入站帧计数用【线上类型】：压缩帧（103）也是一帧，它的"省了多少字节"要看 103 的计数与
        // 随后的 onCompressedFrame(plainBytes)。
        server.metrics().onInboundFrame(msgType, inByteNum);
        if (isCmdPbType(msgType)) {
            // 帧压缩（2026-12-10）：未压缩的 CmdPb 请求单独计数 —— 它是"灰度进度"的唯一读数
            // （替代了"服务端强制要求压缩"那个开关，理由见 EngineMetrics#onCleartextCmdPbRequest）。
            // 放在这里而不是解包分支里：这一条覆盖"所有"明文 CmdPb，包括连接已确认会压缩、
            // 但这一帧仍是明文的情况（客户端中途关掉了出站压缩）。
            server.metrics().onCleartextCmdPbRequest(msgType);
        }
        byte dispatchType = msgType;
        MyByteBuffer dispatchBuf = msgBytes;
        int dispatchBytes = inByteNum;
        if (msgType == MessageTypes.COMPRESSED_ENVELOPE) {
            // 帧压缩 S1（2026-12-09）：拆开压缩外层，按内层类型派发。见 engine/docs/07-frame-compression.md。
            // 【先扣预算、再 inflate】：解压预算必须在花 CPU 之前判，否则"先解 1 MB 再决定该不该解"
            // 等于没有预算（实测 inflate 约 1 GB/s，1 MB 只花 ~1 ms，但每秒几百帧就能占满 EventLoop）。
            int declared = CompressedEnvelope.peekDeclaredLength(msgBytes);
            if (declared > 0 && !chargeInflateBudget(declared, sessionImpl, logTag, inByteNum)) {
                msgBytes.release();
                return;
            }
            CompressedEnvelope.Decoded decoded =
                    CompressedEnvelope.unwrap(msgBytes, CompressedEnvelope.DEFAULT_MAX_PLAIN_BYTES);
            if (decoded == null) {
                // 丢帧不关会话（设计稿第五节）：对端一个小 bug 不该让玩家掉线。
                // 这里必须释放原始帧：解包失败时没有任何处理器会接手它。
                server.metrics().onCompressedFrame(false, inByteNum, 0);
                msgBytes.release();
                // 【连续失败达阈值才关会话】（2026-12-10）：一次失败只丢帧（容忍偶发抖动），
                // 但客户端系统性 bug 会让每一帧都失败 —— 那时"只丢帧"的表现是"请求永远没响应"，
                // 玩家看到的是卡住而不是掉线，服务端只有一串 WARN。见 SessionImpl 的常量注释。
                int consecutive = sessionImpl.recordDecompressFailure();
                if (consecutive >= SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES) {
                    EngineLogger.defaultLog.warn("<{}> 连续 {} 次解压失败（格式 / 声明长度 / 上限不符），"
                                    + "判定对端实现与协议不符，关闭会话（客户端需重连或升级）：{}, frameBytes={}",
                            logTag, consecutive, sessionImpl, inByteNum);
                    // 复用现有的 ILLEGAL_REQUEST：不新增关闭原因（它的语义就是"对端发了非法请求"）。
                    sessionManager.closeSessionAsync(sessionImpl, SessionCloseReason.ILLEGAL_REQUEST, 0);
                } else {
                    EngineLogger.defaultLog.warn("<{}> 压缩帧被拒（格式 / 声明长度 / 上限不符），已丢帧未关会话"
                                    + "（连续第 {} 次，达 {} 次将关会话）：{}, frameBytes={}",
                            logTag, consecutive, SessionImpl.MAX_CONSECUTIVE_DECOMPRESS_FAILURES,
                            sessionImpl, inByteNum);
                }
                return;
            }
            // 成功一次就清零：这是"连续"这个判据的实现方式（偶尔坏一帧的客户端不该被关）。
            sessionImpl.resetDecompressFailures();
            server.metrics().onCompressedFrame(true, inByteNum, decoded.plainBytes());
            // S3：记账"这个对端会发压缩帧"，之后它的响应才可能被压回去（响应跟随请求）。
            sessionImpl.markPeerSupportsCompression();
            // 解包已经把需要的字节复制进新缓冲（Deflate 无法原地解），原始帧在这里就该释放，
            // 否则它要等到 GC 才回收 —— 压缩帧越多，堆外/堆内压力越大。
            msgBytes.release();
            dispatchBuf = decoded.body();
            dispatchType = decoded.type();
            dispatchBytes = decoded.plainBytes();
        }
        // 一次入站消息 = 一条日志链路：traceId 在这里生成，随后由 LogContext.wrap 带过异步边界。
        // 必须还原：IO 线程是所有连接复用的，不还原会让下一个连接的消息带上这个连接的会话键。
        // 用【派发类型】而不是线上类型 103：日志收集端要能按业务消息聚合，103 对排查没有意义。
        LogContext.Snapshot previous = LogContext.openTrace(sessionImpl.getSessionIdKey(), dispatchType);
        // P2-1：入站帧计数在分帧之后（此时才知道整帧字节数），分发耗时只覆盖"分帧 → 交给处理器"。
        long startedNS = System.nanoTime();
        boolean attempted = false;
        boolean handled = false;
        try {
            if (sessionImpl.isWillClose()) {
                if (EngineLogger.defaultLog.isTraceEnabled()) {
                    EngineLogger.defaultLog.trace("<{}> DROP>> {}, type={}, input={}", logTag, sessionImpl, dispatchType, dispatchBuf);
                }
                dispatchBuf.release();
            } else {
                if (EngineLogger.defaultLog.isTraceEnabled()) {
                    EngineLogger.defaultLog.trace("<{}> >> {}, type={}, input={}", logTag, sessionImpl, dispatchType, dispatchBuf);
                }
                MessageHandler messageHandler = server.getMessageHandlerFactory().getMessageHandler(dispatchType);
                attempted = true;
                messageHandler.handleRequest(dispatchBuf, sessionImpl, dispatchBytes);
                handled = true;
            }
        } finally {
            // 只统计"真的交给了处理器"的那些：willClose 丢弃的一条不算失败也不算成功。
            if (attempted) {
                server.metrics().onRequestHandled(dispatchType, System.nanoTime() - startedNS, handled);
            }
            LogContext.restore(previous);
        }
    }
}