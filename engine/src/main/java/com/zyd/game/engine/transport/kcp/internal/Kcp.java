package com.zyd.game.engine.transport.kcp.internal;

/**
 * KCP —— 一个快速可靠协议（ARQ）的<b>纯 Java 移植</b>，逐函数对应上游 C 实现。
 *
 * <h2>来源与许可（改这个文件前必读）</h2>
 * <ul>
 *   <li>上游：<a href="https://github.com/skywind3000/kcp">skywind3000/kcp</a>，
 *       文件 {@code ikcp.c} / {@code ikcp.h}，提交
 *       {@code b1a7a2101dcbb96017681a500d6b82bbe5a88766}（2026-10-17 取）。</li>
 *   <li>许可：<b>MIT</b>，版权 {@code Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)}。
 *       完整许可文本见下（同时登记在 {@code game-platform/THIRD-PARTY-LICENSES.md}）。本文件是衍生作品，
 *       <b>MIT 声明必须保留</b>（删掉它是最常见的违规方式，而且编译器不会提醒你）。
 *       <pre>
 * MIT License
 *
 * Copyright (c) 2017 Lin Wei (skywind3000 at gmail.com)
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 *       </pre></li>
 *   <li>本移植只做了三件“翻译”工作，<b>没有</b>改协议行为：① 用 {@code int} 承载 uint32
 *       （Java 的 int 恰好 32 位，回绕语义与 C 的 uint32 减法一致）；② C 的侵入式链表
 *       换成 {@link LinkedList}；③ 去掉可插拔拥塞控制（{@code IKCPOPS}）与日志钩子 ——
 *       本仓库只需要内置拥塞控制。</li>
 * </ul>
 *
 * <h2>它是什么</h2>
 * 在 UDP 之上提供<b>可靠、有序</b>的字节流 / 消息流：确认、重传（超时 + 快速重传）、
 * 滑动窗口、流控、拥塞控制。它<b>不</b>提供加密、不提供连接握手、不提供拥塞之外的安全属性 ——
 * 加密与身份是另外两层（AEAD 与 UDP 会话认领）。
 *
 * <h2>消息边界（{@code frg}）</h2>
 * 默认 {@code stream = 0}：每次 {@link #send(byte[], int, int)} 是一个<b>消息</b>，
 * 接收端 {@link #recv(byte[], int, int)} 一次返回一个完整消息（跨多个分段时自动合并）。
 * 引擎依赖这一点：<b>一次 send = 一条引擎帧</b>，接收端才能“一条消息当一帧”派发。
 *
 * <h2>时间与并发（最容易被改错的两件事）</h2>
 * <ul>
 *   <li><b>时间戳是 32 位毫秒、允许回绕</b>：调用方传进来的 {@code current} 必须来自
 *       单调时钟（引擎用 {@code System.nanoTime() / 1_000_000} 截成 int）。先后比较一律走
 *       {@link #diff(int, int)}，<b>不要</b>直接比大小 —— 49 天回绕一次，直接比大小会在回绕点
 *       把“刚发的包”判成“很久以前”。</li>
 *   <li><b>非线程安全</b>：所有方法都必须由<b>同一个</b>执行上下文调用。引擎里那个上下文是
 *       DatagramChannel 的 EventLoop（入站、定时器、业务发送都投递到那里）。多线程调用会让
 *       队列/窗口状态错乱，而现象是“偶发丢消息”，极难复现。</li>
 * </ul>
 *
 * <h2>典型调用顺序（服务端与客户端相同）</h2>
 * <ol>
 *   <li>收到 UDP 数据报：{@link #update(int)}（推进时钟）→ {@link #input(byte[], int, int)}
 *       → 循环 {@link #recv(byte[], int, int)} 取完整消息 → {@link #flush()}（把 ACK 发出去）；</li>
 *   <li>要发消息：{@link #send(byte[], int, int)} → {@link #flush()}（或等下一次 update）；</li>
 *   <li>定时器（每 {@code interval} 毫秒）：{@link #update(int)}。</li>
 * </ol>
 *
 * @see KcpOutput
 */
public final class Kcp {

    // ---------------------------------------------------------------- 常量
    // 名字与 ikcp.c 一一对应：改值时先确认上游也改了（否则两端参数语义会分叉）。

    /** 无延迟模式下的最小 RTO（毫秒）。 */
    public static final int RTO_NDL = 30;
    /** 普通模式下的最小 RTO（毫秒）。 */
    public static final int RTO_MIN = 100;
    /** 默认 RTO（毫秒）。 */
    public static final int RTO_DEF = 200;
    /** RTO 上限（毫秒）。 */
    public static final int RTO_MAX = 60000;

    /** 数据分段。 */
    public static final int CMD_PUSH = 81;
    /** 确认。 */
    public static final int CMD_ACK = 82;
    /** 窗口探测（询问对端窗口）。 */
    public static final int CMD_WASK = 83;
    /** 窗口通告（告诉对端我的窗口）。 */
    public static final int CMD_WINS = 84;

    static final int ASK_SEND = 1;
    static final int ASK_TELL = 2;

    /** 默认发送窗口（分段数）。 */
    public static final int WND_SND = 32;
    /** 默认接收窗口（分段数）；KCP 要求 {@code >= 128}（见 {@link #wndSize(int, int)}）。 */
    public static final int WND_RCV = 128;

    /** 默认 MTU（字节）。 */
    public static final int MTU_DEF = 1400;
    /** 默认内部刷新间隔（毫秒）。 */
    public static final int INTERVAL = 100;
    /** 分段头长度（字节）：conv(4) + cmd(1) + frg(1) + wnd(2) + ts(4) + sn(4) + una(4) + len(4)。 */
    public static final int OVERHEAD = 24;

    static final int DEADLINK = 20;
    static final int THRESH_INIT = 2;
    static final int THRESH_MIN = 2;
    static final int PROBE_INIT = 5000;
    static final int PROBE_LIMIT = 120000;
    static final int FASTACK_LIMIT = 5;

    /**
     * 本移植允许的最大 MTU。
     * <p>
     * <b>为什么设上限</b>：① 超过路径 MTU 会被 IP 分片，丢一片整包作废（KCP 的重传按整个分段算，
     * 分片只会让代价更高）；② 拥塞控制里的 {@code mss * mss} 是 32 位运算，MTU 太大时会溢出。
     * 1500 覆盖常见以太网 MTU，需要更大分段时应先确认链路支持不分片。
     */
    public static final int MTU_MAX = 1500;

    // ---------------------------------------------------------------- 连接状态

    /** 连接标识（两端必须相同）。 */
    private final int conv;

    private int mtu = MTU_DEF;
    private int mss = MTU_DEF - OVERHEAD;

    /** {@code 0} = 正常；{@code -1} = 死链（某分段重传次数达到 {@code deadLink}）。 */
    private int state;

    private int sndUna;
    private int sndNxt;
    private int rcvNxt;

    private int tsRecent;
    private int tsLastack;
    private int ssthresh = THRESH_INIT;

    private int rxRttval;
    private int rxSrtt;
    private int rxRto = RTO_DEF;
    private int rxMinrto = RTO_MIN;

    private int sndWnd = WND_SND;
    private int rcvWnd = WND_RCV;
    private int rmtWnd = WND_RCV;
    private int cwnd;
    private int probe;

    private int current;
    private int interval = INTERVAL;
    private int tsFlush = INTERVAL;
    private int xmit;

    private int nrcvBuf;
    private int nsndBuf;
    private int nrcvQue;
    private int nsndQue;

    private int nodelay;
    private int updated;

    private int tsProbe;
    private int probeWait;

    private int deadLink = DEADLINK;
    private int incr;

    /** 侵入式双向队列：省掉每次入队的 LinkedList.Node 分配（P0-4）。 */
    private static final class SegList {
        KcpSegment head;
        KcpSegment tail;

        boolean isEmpty() { return head == null; }
        KcpSegment first() { return head; }
        KcpSegment last() { return tail; }
    }

    private final SegList sndQueue = new SegList();
    private final SegList rcvQueue = new SegList();
    private final SegList sndBuf = new SegList();
    private final SegList rcvBuf = new SegList();

    private static void pushBack(SegList list, KcpSegment seg) {
        seg.prev = list.tail;
        seg.next = null;
        if (list.tail != null) {
            list.tail.next = seg;
        } else {
            list.head = seg;
        }
        list.tail = seg;
    }

    private static void pushFront(SegList list, KcpSegment seg) {
        seg.prev = null;
        seg.next = list.head;
        if (list.head != null) {
            list.head.prev = seg;
        } else {
            list.tail = seg;
        }
        list.head = seg;
    }

    private static void insertAfter(SegList list, KcpSegment at, KcpSegment seg) {
        // 插在 at 之后；at == null 表示插到队头
        if (at == null) {
            pushFront(list, seg);
            return;
        }
        seg.prev = at;
        seg.next = at.next;
        if (at.next != null) {
            at.next.prev = seg;
        } else {
            list.tail = seg;
        }
        at.next = seg;
    }

    private static void unlink(SegList list, KcpSegment seg) {
        if (seg.prev != null) {
            seg.prev.next = seg.next;
        } else {
            list.head = seg.next;
        }
        if (seg.next != null) {
            seg.next.prev = seg.prev;
        } else {
            list.tail = seg.prev;
        }
        seg.prev = null;
        seg.next = null;
    }

    /** ACK 列表：{@code [sn0, ts0, sn1, ts1, ...]}，按需扩容。 */
    private int[] ackList;
    private int ackCount;
    private int ackBlock;

    private int fastResend;
    private int fastLimit = FASTACK_LIMIT;
    private int nocwnd;
    private int stream;

    private KcpOutput output;

    /** 组包缓冲区（复用；回调方必须立刻复制，见 {@link KcpOutput}）。 */
    private byte[] buffer = new byte[(MTU_DEF + OVERHEAD) * 3];

    /**
     * 建一个连接。
     *
     * @param conv 连接标识（两端必须一致；服务端按“对端地址 + conv”建连接）
     */
    public Kcp(int conv) {
        this.conv = conv;
    }

    /** 设置输出出口；必须在第一次 {@link #flush()} 之前设置，否则数据报无处可去。 */
    public void setOutput(KcpOutput output) {
        this.output = output;
    }

    public int conv() {
        return conv;
    }

    /** 是否已经死链（重传次数达到上限）。死链后调用方应关会话，而不是继续重传。 */
    public boolean isDead() {
        return state == -1;
    }

    /** 当前 RTO（毫秒）；排查“为什么重传这么慢/这么快”时看它。 */
    public int rto() {
        return rxRto;
    }

    /** 平滑 RTT（毫秒）；0 = 还没有样本。 */
    public int srtt() {
        return rxSrtt;
    }

    /** RTT 抖动（毫秒）。 */
    public int rttval() {
        return rxRttval;
    }

    /** 待发送 + 已发送未确认的分段数（应用层的背压判据）。 */
    public int waitSnd() {
        return nsndBuf + nsndQue;
    }

    /**
     * 是否还有<b>需要 flush 出去</b>的东西：待发数据 / 已发未确认数据 / 待回 ACK / 窗口探测。
     *
     * <h2>为什么需要它（P1-2 时间轮，2026-12-07）</h2>
     * {@link #check(int)} 在 {@code updated == 0} 时返回 {@code current}，如果直接把它当
     * "下次到期时间"，空闲连接会每毫秒醒一次（忙等）。调用方应当先问本方法：
     * <b>什么都要发</b>时完全不需要定时器（既不用 flush ACK，也没有要重传的分段），
     * 只有需要时才按 {@link #interval()} 推进。
     * <p>
     * <b>为什么包含 {@code tsProbe}/{@code probeWait}</b>：对端通告窗口为 0 时，KCP 靠周期性的
     * 窗口探测来恢复；那也是一种"有待办"，不能因为没数据就停掉。
     * <p>
     * <b>不包含 {@code updated}</b>：{@code updated == 0} 只表示"还没调用过 update"，而
     * {@code send()} 进的是 {@code sndQueue} —— 那正是需要一次 update/flush 的情形。
     *
     * @return 有需要 flush 的内容时返回 {@code true}
     */
    public boolean pendingOutput() {
        return ackCount > 0 || !sndQueue.isEmpty() || !sndBuf.isEmpty() || tsProbe != 0 || probeWait != 0;
    }

    /** 接收队列里已就绪的分段数。 */
    public int rcvQueueSize() {
        return nrcvQue;
    }

    /** 发送窗口（分段数）；{@code 0} 表示对端通告窗口为 0（或还没收到过对端包）。 */
    public int remoteWindow() {
        return rmtWnd;
    }

    /**
     * 32 位时间/序号差值（对应 C 的 {@code _itimediff}）。
     * <p>
     * <b>为什么不能直接比大小</b>：KCP 的 sn / ts 是 uint32，允许回绕。Java 的 int 减法
     * 与 uint32 减法在“模 2^32 后取有符号结果”这一点上完全一致，所以这个函数就是回绕安全的比较。
     *
     * @return 正数 = {@code later} 在 {@code earlier} 之后
     */
    public static int diff(int later, int earlier) {
        return later - earlier;
    }

    // ---------------------------------------------------------------- 发送

    /**
     * 把一条消息放进发送队列（{@code stream == 0} 时保留消息边界）。
     *
     * @param data   负载
     * @param offset 起始偏移
     * @param len    长度；{@code <= 0} 时发送一个空分段（KCP 允许，但引擎不会这么用）
     * @return 实际接收的字节数；{@code -2} = 消息太大（分段数达到接收窗口上限）
     */
    public int send(byte[] data, int offset, int len) {
        if (len < 0) {
            return -1;
        }
        int sent = 0;

        // 流模式：尽量把新字节接在队列里最后一段后面（与 C 实现一致）。
        if (stream != 0 && !sndQueue.isEmpty()) {
            KcpSegment old = sndQueue.last();
            if (old.len < mss) {
                int capacity = mss - old.len;
                int extend = Math.min(len, capacity);
                KcpSegment seg = new KcpSegment();
                seg.data = new byte[old.len + extend];
                System.arraycopy(old.data, 0, seg.data, 0, old.len);
                if (data != null) {
                    System.arraycopy(data, offset, seg.data, old.len, extend);
                }
                seg.len = old.len + extend;
                seg.frg = 0;
                unlink(sndQueue, old);
                pushBack(sndQueue, seg);
                offset += extend;
                len -= extend;
                sent = extend;
            }
            if (len <= 0) {
                return sent;
            }
        }

        int count = (len <= mss) ? 1 : (len + mss - 1) / mss;
        if (count >= WND_RCV) {
            if (stream != 0 && sent > 0) {
                return sent;
            }
            return -2;
        }
        if (count == 0) {
            count = 1;
        }

        for (int i = 0; i < count; i++) {
            int size = Math.min(len, mss);
            KcpSegment seg = new KcpSegment();
            seg.data = new byte[size];
            if (data != null && len > 0) {
                System.arraycopy(data, offset, seg.data, 0, size);
            }
            seg.len = size;
            seg.frg = (stream == 0) ? (count - i - 1) : 0;
            pushBack(sndQueue, seg);
            nsndQue++;
            offset += size;
            len -= size;
            sent += size;
        }
        return sent;
    }

    // ---------------------------------------------------------------- 接收

    /**
     * 取下一条<b>完整</b>消息。
     *
     * @param buffer 目标数组
     * @param offset 写入起始偏移
     * @param maxLen 目标数组可用长度
     * @return 消息长度；{@code -1} = 还没有完整消息；{@code -2} = 消息尚未收齐；
     *         {@code -3} = 目标数组太小（{@code maxLen} 小于 {@link #peekSize()}）
     */
    public int recv(byte[] buffer, int offset, int maxLen) {
        if (rcvQueue.isEmpty()) {
            return -1;
        }
        int peek = peekSize();
        if (peek < 0) {
            return -2;
        }
        if (peek > maxLen) {
            return -3;
        }

        boolean recover = nrcvQue >= rcvWnd;
        int len = 0;
        while (!rcvQueue.isEmpty()) {
            KcpSegment seg = rcvQueue.first();
            System.arraycopy(seg.data, 0, buffer, offset + len, seg.len);
            len += seg.len;
            int fragment = seg.frg;
            unlink(rcvQueue, seg);
            nrcvQue--;
            if (fragment == 0) {
                break;
            }
        }

        moveRcvBufToQueue();

        if (nrcvQue < rcvWnd && recover) {
            // 告诉对端我的窗口开了（下一次 flush 发 WINS）
            probe |= ASK_TELL;
        }
        return len;
    }

    /**
     * 下一条完整消息的字节数。
     *
     * @return {@code -1} = 还没有完整消息（或分段还没收齐）
     */
    public int peekSize() {
        if (rcvQueue.isEmpty()) {
            return -1;
        }
        KcpSegment seg = rcvQueue.first();
        if (seg.frg == 0) {
            return seg.len;
        }
        if (nrcvQue < seg.frg + 1) {
            return -1;
        }
        int length = 0;
        for (KcpSegment s = seg; s != null; s = s.next) {
            length += s.len;
            if (s.frg == 0) {
                break;
            }
        }
        return length;
    }

    // ---------------------------------------------------------------- 输入

    /**
     * 喂入一个 UDP 数据报（里面可以是 1..N 个 KCP 分段）。
     * <p>
     * <b>调用前应先 {@link #update(int)}</b>：RTT 采样用的是 {@code current}，
     * 而 {@code current} 只在 {@code update} 里更新（与 C 的调用约定一致）。
     *
     * @return {@code 0} = 正常；{@code -1} / {@code -2} / {@code -3} = 数据报非法
     *         （conv 不匹配 / 长度越界 / 命令字非法）。调用方应丢弃这个数据报，
     *         <b>不要</b>因此关闭连接 —— 源地址可伪造（与裸 UDP 同一条判据）。
     */
    public int input(byte[] data, int offset, int size) {
        if (data == null || size < OVERHEAD) {
            return -1;
        }
        int prevUna = sndUna;
        int pos = offset;
        boolean hasAck = false;
        int maxack = 0;
        int latestTs = 0;

        while (size >= OVERHEAD) {
            int conv = decode32(data, pos);
            if (conv != this.conv) {
                return -1;
            }
            int cmd = data[pos + 4] & 0xFF;
            int frg = data[pos + 5] & 0xFF;
            int wnd = decode16(data, pos + 6);
            int ts = decode32(data, pos + 8);
            int sn = decode32(data, pos + 12);
            int una = decode32(data, pos + 16);
            int len = decode32(data, pos + 20);
            pos += OVERHEAD;
            size -= OVERHEAD;

            if (len < 0 || size < len) {
                return -2;
            }
            if (cmd != CMD_PUSH && cmd != CMD_ACK && cmd != CMD_WASK && cmd != CMD_WINS) {
                return -3;
            }

            rmtWnd = wnd;
            parseUna(una);
            shrinkBuf();

            if (cmd == CMD_ACK) {
                if (diff(current, ts) >= 0) {
                    updateAck(diff(current, ts));
                }
                parseAck(sn);
                shrinkBuf();
                if (!hasAck) {
                    hasAck = true;
                    maxack = sn;
                    latestTs = ts;
                } else if (diff(sn, maxack) > 0) {
                    // IKCP_FASTACK_CONSERVE：只有更新的时间戳才算“更晚的 ACK”
                    if (diff(ts, latestTs) > 0) {
                        maxack = sn;
                        latestTs = ts;
                    }
                }
            } else if (cmd == CMD_PUSH) {
                if (diff(sn, rcvNxt + rcvWnd) < 0) {
                    ackPush(sn, ts);
                    if (diff(sn, rcvNxt) >= 0) {
                        KcpSegment seg = new KcpSegment();
                        seg.conv = conv;
                        seg.cmd = cmd;
                        seg.frg = frg;
                        seg.wnd = wnd;
                        seg.ts = ts;
                        seg.sn = sn;
                        seg.una = una;
                        seg.len = len;
                        seg.data = new byte[len];
                        System.arraycopy(data, pos, seg.data, 0, len);
                        parseData(seg);
                    }
                }
            } else if (cmd == CMD_WASK) {
                probe |= ASK_TELL;
            }
            // CMD_WINS：什么都不用做（对端窗口已经通过 rmtWnd = wnd 生效）

            pos += len;
            size -= len;
        }

        if (hasAck) {
            parseFastack(maxack, latestTs);
        }

        // 内置拥塞控制：有新的确认就增长窗口（对应 ikcp.c 的 on_ack 默认实现）。
        if (diff(sndUna, prevUna) > 0 && cwnd < rmtWnd) {
            int mss = this.mss;
            if (cwnd < ssthresh) {
                cwnd++;
                incr += mss;
            } else {
                if (incr < mss) {
                    incr = mss;
                }
                incr += (mss * mss) / incr + (mss / 16);
                if ((cwnd + 1) * mss <= incr) {
                    cwnd = (incr + mss - 1) / (mss > 0 ? mss : 1);
                }
            }
            if (cwnd > rmtWnd) {
                cwnd = rmtWnd;
                incr = rmtWnd * mss;
            }
        }
        return 0;
    }

    // ---------------------------------------------------------------- 定时

    /**
     * 推进时钟，并在到了刷新间隔时 {@link #flush()}。
     * <p>
     * <b>必须周期性调用</b>（间隔 = {@link #interval()}）：重传、ACK、窗口探测都只在这里推进。
     * 不调用的后果是“发出去的消息永远不重传”，而它看起来像“网络丢包”。
     *
     * @param current 当前时间（32 位毫秒，允许回绕；见 {@link #diff(int, int)}）
     */
    public void update(int current) {
        this.current = current;
        if (updated == 0) {
            updated = 1;
            tsFlush = current;
        }
        int slap = diff(current, tsFlush);
        if (slap >= 10000 || slap < -10000) {
            tsFlush = current;
            slap = 0;
        }
        if (slap >= 0) {
            tsFlush += interval;
            if (diff(current, tsFlush) >= 0) {
                tsFlush = current + interval;
            }
            flush();
        }
    }

    /**
     * 下一次该调用 {@link #update(int)} 的时间点（对应 {@code ikcp_check}）。
     * <p>
     * 给“连接数很多、不想每毫秒扫一遍”的场景用：它把“刷新间隔”与“最近的重传时间”取小。
     */
    public int check(int current) {
        int tsFlush = this.tsFlush;
        if (updated == 0) {
            return current;
        }
        if (diff(current, tsFlush) >= 10000 || diff(current, tsFlush) < -10000) {
            tsFlush = current;
        }
        if (diff(current, tsFlush) >= 0) {
            return current;
        }
        int tmFlush = diff(tsFlush, current);
        int tmPacket = Integer.MAX_VALUE;
        for (KcpSegment seg = sndBuf.first(); seg != null; seg = seg.next) {
            int d = diff(seg.resendts, current);
            if (d <= 0) {
                return current;
            }
            if (d < tmPacket) {
                tmPacket = d;
            }
        }
        int minimal = Math.min(tmPacket, tmFlush);
        if (minimal >= interval) {
            minimal = interval;
        }
        return current + minimal;
    }

    /**
     * 把待发数据、ACK、窗口探测组成数据报并通过 {@link KcpOutput} 发出。
     * <p>
     * <b>没有调用过 {@link #update(int)} 时什么都不做</b>（{@code updated == 0}）——
     * 这是 C 的约定，不是缺陷：它保证第一次发送前时钟已经推进过。
     */
    public void flush() {
        if (updated == 0) {
            return;
        }
        int current = this.current;
        byte[] buffer = this.buffer;
        int ptr = 0;
        int priorCwnd = cwnd;

        KcpSegment seg = new KcpSegment();
        seg.conv = conv;
        seg.cmd = CMD_ACK;
        seg.frg = 0;
        seg.wnd = wndUnused();
        seg.una = rcvNxt;
        seg.len = 0;
        seg.sn = 0;
        seg.ts = 0;

        // 1) ACK
        int count = ackCount;
        for (int i = 0; i < count; i++) {
            if (ptr + OVERHEAD > mtu) {
                output(buffer, 0, ptr);
                ptr = 0;
            }
            seg.sn = ackList[i * 2];
            seg.ts = ackList[i * 2 + 1];
            ptr = encodeSeg(buffer, ptr, seg);
        }
        ackCount = 0;

        // 2) 对端窗口为 0 时的探测
        if (rmtWnd == 0) {
            if (probeWait == 0) {
                probeWait = PROBE_INIT;
                tsProbe = current + probeWait;
            } else if (diff(current, tsProbe) >= 0) {
                if (probeWait < PROBE_INIT) {
                    probeWait = PROBE_INIT;
                }
                probeWait += probeWait / 2;
                if (probeWait > PROBE_LIMIT) {
                    probeWait = PROBE_LIMIT;
                }
                tsProbe = current + probeWait;
                probe |= ASK_SEND;
            }
        } else {
            tsProbe = 0;
            probeWait = 0;
        }

        if ((probe & ASK_SEND) != 0) {
            seg.cmd = CMD_WASK;
            if (ptr + OVERHEAD > mtu) {
                output(buffer, 0, ptr);
                ptr = 0;
            }
            ptr = encodeSeg(buffer, ptr, seg);
        }
        if ((probe & ASK_TELL) != 0) {
            seg.cmd = CMD_WINS;
            if (ptr + OVERHEAD > mtu) {
                output(buffer, 0, ptr);
                ptr = 0;
            }
            ptr = encodeSeg(buffer, ptr, seg);
        }
        probe = 0;

        // 3) 把发送队列搬进发送缓冲（受窗口限制）
        int sendCwnd = Math.min(sndWnd, rmtWnd);
        if (nocwnd == 0) {
            sendCwnd = Math.min(cwnd, sendCwnd);
        }
        while (diff(sndNxt, sndUna + sendCwnd) < 0) {
            KcpSegment newseg = sndQueue.first();
            if (newseg == null) {
                break;
            }
            unlink(sndQueue, newseg);
            pushBack(sndBuf, newseg);
            nsndQue--;
            nsndBuf++;

            newseg.conv = conv;
            newseg.cmd = CMD_PUSH;
            newseg.wnd = seg.wnd;
            newseg.ts = current;
            newseg.sn = sndNxt++;
            newseg.una = rcvNxt;
            newseg.resendts = current;
            newseg.rto = rxRto;
            newseg.fastack = 0;
            newseg.xmit = 0;
        }

        long resent = fastResend > 0 ? fastResend : 0xFFFFFFFFL;
        int rtomin = nodelay == 0 ? (rxRto >> 3) : 0;

        boolean change = false;
        boolean lost = false;
        for (KcpSegment segment = sndBuf.first(); segment != null; segment = segment.next) {
            boolean needsend = false;
            if (segment.xmit == 0) {
                needsend = true;
                segment.xmit++;
                segment.rto = rxRto;
                segment.resendts = current + segment.rto + rtomin;
            } else if (diff(current, segment.resendts) >= 0) {
                needsend = true;
                segment.xmit++;
                xmit++;
                if (nodelay == 0) {
                    segment.rto += Math.max(segment.rto, rxRto);
                } else {
                    int step = nodelay < 2 ? segment.rto : rxRto;
                    segment.rto += step / 2;
                }
                segment.resendts = current + segment.rto;
                lost = true;
            } else if ((long) segment.fastack >= resent) {
                if (segment.xmit <= fastLimit || fastLimit <= 0) {
                    needsend = true;
                    segment.xmit++;
                    segment.fastack = 0;
                    segment.resendts = current + segment.rto;
                    change = true;
                }
            }

            if (needsend) {
                segment.ts = current;
                segment.wnd = seg.wnd;
                segment.una = rcvNxt;

                int need = OVERHEAD + segment.len;
                if (ptr + need > mtu) {
                    output(buffer, 0, ptr);
                    ptr = 0;
                }
                ptr = encodeSeg(buffer, ptr, segment);
                if (segment.len > 0) {
                    System.arraycopy(segment.data, 0, buffer, ptr, segment.len);
                    ptr += segment.len;
                }
                if (segment.xmit >= deadLink) {
                    state = -1;
                }
            }
        }

        if (ptr > 0) {
            output(buffer, 0, ptr);
        }

        if (change) {
            int inflight = sndNxt - sndUna;
            ssthresh = inflight / 2;
            if (ssthresh < THRESH_MIN) {
                ssthresh = THRESH_MIN;
            }
            cwnd = ssthresh + (int) resent;
            incr = cwnd * mss;
        }
        if (lost) {
            ssthresh = priorCwnd / 2;
            if (ssthresh < THRESH_MIN) {
                ssthresh = THRESH_MIN;
            }
            cwnd = 1;
            incr = mss;
        }
        if (cwnd < 1) {
            cwnd = 1;
            incr = mss;
        }
    }

    // ---------------------------------------------------------------- 参数

    /**
     * 设置 MTU（同时决定 {@code mss = mtu - 24}）。
     *
     * @throws IllegalArgumentException MTU 不在 {@code [50, MTU_MAX]} 内
     */
    public void setMtu(int mtu) {
        if (mtu < 50 || mtu > MTU_MAX) {
            throw new IllegalArgumentException("KCP MTU 必须在 [50, " + MTU_MAX + "] 内，实际=" + mtu);
        }
        this.mtu = mtu;
        this.mss = mtu - OVERHEAD;
        this.buffer = new byte[(mtu + OVERHEAD) * 3];
    }

    /**
     * 设置窗口（分段数）。
     * <p>
     * <b>接收窗口有下限 128</b>（与 C 一致）：一条消息最多 128 个分段，接收窗口小于它会让
     * “大消息永远收不齐”。所以这里按上限处理，而不是接受更小的值。
     */
    public void wndSize(int sndwnd, int rcvwnd) {
        if (sndwnd > 0) {
            sndWnd = sndwnd;
        }
        if (rcvwnd > 0) {
            rcvWnd = Math.max(rcvwnd, WND_RCV);
        }
    }

    /**
     * 配置“快模式”（对应 {@code ikcp_nodelay}）。
     *
     * @param nodelay  0 = 普通（RTO 下限 100ms）；1 = 无延迟（RTO 下限 30ms）；2 = 更激进的重传步长
     * @param interval 内部刷新间隔（毫秒），会被夹到 {@code [10, 5000]}
     * @param resend   快速重传阈值（0 = 关闭）
     * @param nc       1 = 关闭拥塞控制（游戏/局域网常用）
     */
    public void nodelay(int nodelay, int interval, int resend, int nc) {
        if (nodelay >= 0) {
            this.nodelay = nodelay;
            this.rxMinrto = nodelay != 0 ? RTO_NDL : RTO_MIN;
        }
        if (interval >= 0) {
            if (interval > 5000) {
                interval = 5000;
            } else if (interval < 10) {
                interval = 10;
            }
            this.interval = interval;
        }
        if (resend >= 0) {
            this.fastResend = resend;
        }
        if (nc >= 0) {
            this.nocwnd = nc;
        }
    }

    /** 内部刷新间隔（毫秒）；定时器应按它调度。 */
    public int interval() {
        return interval;
    }

    /** 当前 MTU（字节）。 */
    public int mtu() {
        return mtu;
    }

    /** 当前 MSS（= MTU - 24）。 */
    public int mss() {
        return mss;
    }

    // ---------------------------------------------------------------- 内部：队列与统计

    private int wndUnused() {
        if (nrcvQue < rcvWnd) {
            return rcvWnd - nrcvQue;
        }
        return 0;
    }

    private void shrinkBuf() {
        KcpSegment first = sndBuf.first();
        sndUna = first != null ? first.sn : sndNxt;
    }

    private void updateAck(int rtt) {
        if (rxSrtt == 0) {
            rxSrtt = rtt;
            rxRttval = rtt / 2;
        } else {
            int delta = rtt - rxSrtt;
            if (delta < 0) {
                delta = -delta;
            }
            rxRttval = (3 * rxRttval + delta) / 4;
            rxSrtt = (7 * rxSrtt + rtt) / 8;
            if (rxSrtt < 1) {
                rxSrtt = 1;
            }
        }
        int rto = rxSrtt + Math.max(interval, 4 * rxRttval);
        rxRto = Math.max(rxMinrto, Math.min(rto, RTO_MAX));
    }

    private void parseAck(int sn) {
        if (diff(sn, sndUna) < 0 || diff(sn, sndNxt) >= 0) {
            return;
        }
        KcpSegment seg = sndBuf.first();
        while (seg != null) {
            KcpSegment next = seg.next;
            if (sn == seg.sn) {
                unlink(sndBuf, seg);
                nsndBuf--;
                break;
            }
            if (diff(sn, seg.sn) < 0) {
                break;
            }
            seg = next;
        }
    }

    private void parseUna(int una) {
        KcpSegment seg = sndBuf.first();
        while (seg != null) {
            KcpSegment next = seg.next;
            if (diff(una, seg.sn) > 0) {
                unlink(sndBuf, seg);
                nsndBuf--;
            } else {
                break;
            }
            seg = next;
        }
    }

    private void parseFastack(int sn, int ts) {
        if (diff(sn, sndUna) < 0 || diff(sn, sndNxt) >= 0) {
            return;
        }
        for (KcpSegment seg = sndBuf.first(); seg != null; seg = seg.next) {
            if (diff(sn, seg.sn) < 0) {
                break;
            } else if (sn != seg.sn) {
                // IKCP_FASTACK_CONSERVE：只统计“比它晚发出”的确认
                if (diff(ts, seg.ts) >= 0) {
                    seg.fastack++;
                }
            }
        }
    }

    private void ackPush(int sn, int ts) {
        int newsize = ackCount + 1;
        if (newsize > ackBlock) {
            int newblock = 8;
            while (newblock < newsize) {
                newblock <<= 1;
            }
            int[] acklist = new int[newblock * 2];
            if (ackList != null) {
                System.arraycopy(ackList, 0, acklist, 0, ackCount * 2);
            }
            ackList = acklist;
            ackBlock = newblock;
        }
        ackList[ackCount * 2] = sn;
        ackList[ackCount * 2 + 1] = ts;
        ackCount++;
    }

    /**
     * 收下一个数据分段：按 sn 插进 {@code rcvBuf}（升序），再把连续的部分挪进 {@code rcvQueue}。
     * <p>
     * 与 C 一样，<b>重复分段也照常尝试挪队列</b> —— 重复包本身没价值，但它可能让我们
     * 发现“之前缺的那一段已经补上了”。
     */
    private void parseData(KcpSegment newseg) {
        int sn = newseg.sn;
        if (diff(sn, rcvNxt + rcvWnd) >= 0 || diff(sn, rcvNxt) < 0) {
            return;
        }

        boolean repeat = false;
        boolean inserted = false;
        KcpSegment seg = rcvBuf.last();
        while (seg != null) {
            if (seg.sn == sn) {
                repeat = true;
                break;
            }
            if (diff(sn, seg.sn) > 0) {
                insertAfter(rcvBuf, seg, newseg);
                nrcvBuf++;
                inserted = true;
                break;
            }
            seg = seg.prev;
        }
        if (!repeat && !inserted) {
            pushFront(rcvBuf, newseg);
            nrcvBuf++;
        }

        moveRcvBufToQueue();
    }

    private void moveRcvBufToQueue() {
        while (!rcvBuf.isEmpty()) {
            KcpSegment seg = rcvBuf.first();
            if (seg.sn == rcvNxt && nrcvQue < rcvWnd) {
                unlink(rcvBuf, seg);
                nrcvBuf--;
                pushBack(rcvQueue, seg);
                nrcvQue++;
                rcvNxt++;
            } else {
                break;
            }
        }
    }

    // ---------------------------------------------------------------- 编码

    private static int encodeSeg(byte[] buf, int ptr, KcpSegment seg) {
        ptr = encode32(buf, ptr, seg.conv);
        buf[ptr++] = (byte) seg.cmd;
        buf[ptr++] = (byte) seg.frg;
        ptr = encode16(buf, ptr, seg.wnd);
        ptr = encode32(buf, ptr, seg.ts);
        ptr = encode32(buf, ptr, seg.sn);
        ptr = encode32(buf, ptr, seg.una);
        ptr = encode32(buf, ptr, seg.len);
        return ptr;
    }

    private static int encode16(byte[] buf, int ptr, int value) {
        buf[ptr] = (byte) value;
        buf[ptr + 1] = (byte) (value >>> 8);
        return ptr + 2;
    }

    private static int encode32(byte[] buf, int ptr, int value) {
        buf[ptr] = (byte) value;
        buf[ptr + 1] = (byte) (value >>> 8);
        buf[ptr + 2] = (byte) (value >>> 16);
        buf[ptr + 3] = (byte) (value >>> 24);
        return ptr + 4;
    }

    static int decode16(byte[] buf, int ptr) {
        return (buf[ptr] & 0xFF) | ((buf[ptr + 1] & 0xFF) << 8);
    }

    static int decode32(byte[] buf, int ptr) {
        return (buf[ptr] & 0xFF)
                | ((buf[ptr + 1] & 0xFF) << 8)
                | ((buf[ptr + 2] & 0xFF) << 16)
                | ((buf[ptr + 3] & 0xFF) << 24);
    }

    /**
     * 读一个数据报的 conv（前 4 字节，小端）。
     * <p>
     * 给“按 (源地址, conv) 找连接”的入站路径用：必须在 {@link #input} 之前读，
     * 因为一个端点上有多个连接。
     *
     * @return conv；数据报不足 4 字节时返回 {@code 0}（调用方应先判长度）
     */
    public static int readConv(byte[] datagram, int offset, int length) {
        if (length < 4) {
            return 0;
        }
        return decode32(datagram, offset);
    }

    private void output(byte[] data, int offset, int length) {
        if (length <= 0 || output == null) {
            return;
        }
        output.output(data, offset, length, this);
    }
}
