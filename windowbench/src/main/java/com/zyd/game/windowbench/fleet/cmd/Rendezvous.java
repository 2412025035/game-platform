package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.RendezvousStat;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * <b>跨玩家会合点</b>：多玩家交互（A 建队 → B 加入）唯一被允许的跨玩家数据通道。
 *
 * <h2>为什么需要它，以及为什么它必须"窄"</h2>
 * {@link CommandContext} 的约定是"每玩家一份、互不可见"，那条约定让"跨玩家串数据"
 * 这类最难查的缺陷无处藏身。但"A 建了队、B 要知道队号"<b>本质上就是共享状态</b> ——
 * 假装它不存在，脚本就没法表达交互。
 * <p>
 * 所以做法不是放开 {@link CommandContext}，而是把共享收敛到<b>这一个对象、两个方法</b>：
 * {@link #publish} 与 {@link #take}。凡是跨玩家的信息流都必须从这里过，
 * 于是"谁在等谁"变成了可计数的对象（见 {@link #stats()}），而不是散落在某个变量里。
 * 加锁是必要的（这里就是共享状态），但共享面只有这么窄。
 *
 * <h2>两种配对模型，同一套实现</h2>
 * 值的归属由 {@code key} 决定：
 * <ul>
 *   <li>{@code key="${group}"} —— <b>确定性配对</b>：第 k 组的队长只和第 k 组的队员会合。
 *       分组由序号推出，所以同一份编排跑两遍配对完全一样，队伍数 = 玩家数 / 组大小。
 *       <b>压测用这个</b>：容量结论里不该多一个"这次谁跟谁配上了"的随机变量。</li>
 *   <li>{@code key} 固定（例如 {@code "any"}）—— <b>抢单</b>：所有发布方共用一个队列，
 *       取用方拿到谁的就是谁的。对掉线更宽容（少一个发布方就少配一组，不会连锁失败），
 *       代价是配对随机、队伍数不确定。</li>
 * </ul>
 * 两种只是 {@code key} 取法不同，机制完全一样 —— 所以不需要两套代码。
 *
 * <h2>有界等待是硬约定</h2>
 * {@link #take} 的等待上限由调用方给，且<b>不允许</b>无限等：这个工程在
 * "无上界等待"上吃过亏（WebSocket 建连/握手曾经没有上界，表现为整轮静默卡死）。
 * {@code timeoutMs <= 0} 解释为"只查一次，立刻返回"（非阻塞）。
 *
 * <h2>并发约定</h2>
 * 被全部玩家线程并发使用；内部用 {@link ConcurrentHashMap} + 每 key 一个
 * {@link LinkedBlockingQueue}（它自带阻塞语义，不需要自己写条件变量）。
 * 计数用 {@link LongAdder}（高并发自增不争用）。
 * <b>队列本身不设上限</b>：发布方最多就是玩家数，量级受控；而"发布了没人取"
 * 会体现在 {@link #stats()} 的 {@code published > taken} 上，是可见的。
 */
public final class Rendezvous {

    private final ConcurrentHashMap<String, Channel> channels = new ConcurrentHashMap<>();

    /**
     * 把值放进某个通道的某个分组里。
     *
     * @param channel 通道名（例如 {@code teamId}）
     * @param key     分组键（决定谁能取到它；见类注释里的两种模型）
     * @param value   值（一律按字符串传；数字在发布/取用两端各自解析）
     */
    public void publish(String channel, String key, String value) {
        channelOf(channel).queueOf(key).offer(value);
        channelOf(channel).published.increment();
    }

    /**
     * 从某个通道的某个分组里取一个值，<b>有界等待</b>。
     *
     * @param timeoutMs 等待上限（毫秒）；{@code <= 0} 表示只查一次不等待
     * @return 取到的值；<b>等超时返回 null</b>（由调用方决定怎么报，见 {@link TakeCommand}）
     * @throws InterruptedException 等待期间被中断（收工时会发生，按中断语义向上传）
     */
    public String take(String channel, String key, long timeoutMs) throws InterruptedException {
        Channel ch = channelOf(channel);
        BlockingQueue<String> queue = ch.queueOf(key);
        String value = timeoutMs <= 0
                ? queue.poll()
                : queue.poll(timeoutMs, TimeUnit.MILLISECONDS);
        if (value == null) {
            ch.waitedOut.increment();
            return null;
        }
        ch.taken.increment();
        return value;
    }

    /**
     * 全部通道的状态快照（报告用）。
     * <p>
     * 返回的是<b>快照</b>而不是活视图：渲染发生在主线程、写入发生在各玩家线程，
     * 返回活视图会让渲染期间的写入改变正在打印的行（报告自相矛盾）。
     */
    public List<RendezvousStat> stats() {
        List<RendezvousStat> out = new ArrayList<>();
        // 按通道名字典序：报告要能跨轮次对比，顺序不能随注册先后变化。
        new java.util.TreeMap<>(channels).forEach((name, channel) -> out.add(
                new RendezvousStat(name, channel.published.sum(), channel.taken.sum(),
                        channel.waitedOut.sum())));
        return List.copyOf(out);
    }

    /**
     * 清空计数（<b>不清队列</b>）。
     * <p>
     * 用途：{@code --sweep} 会用同一份编排跑多个档位，而编排对象是同一个实例 ——
     * 不清计数就会把三个档位的数累加在一起，报告上的"发布 90"其实每档只有 30。
     * 队列不清是刻意的：清队列会让"上一档遗留的值"变成"下一档的假成功"，
     * 那比计数偏大危险得多（前者只是读错数，后者是假的干净）。
     */
    public void resetCounters() {
        channels.values().forEach(Channel::resetCounters);
    }

    private Channel channelOf(String channel) {
        return channels.computeIfAbsent(channel, Channel::new);
    }

    /**
     * 取用方等超时。<b>这是一个"编排前提不成立"的信号，不是服务端故障</b>：
     * 它意味着发布方那一侧没跑到发布那一步（登录失败 / 建队被拒 / 被业务拒绝带走）。
     * 单独一个异常类型是为了让用例与排查能一眼认出它，而不是混在
     * {@code IllegalStateException} 里靠读消息判断。
     */
    public static final class WaitTimeout extends IllegalStateException {

        private static final long serialVersionUID = 1L;

        private final transient RendezvousStat stat;

        WaitTimeout(String message, RendezvousStat stat) {
            super(message);
            this.stat = stat;
        }

        /** 抛出时刻该通道的计数快照。 */
        public RendezvousStat stat() {
            return stat;
        }
    }

    /**
     * 一个通道：按 key 分组的队列 + 三个计数。
     */
    private static final class Channel {

        private final String name;
        private final ConcurrentHashMap<String, BlockingQueue<String>> queues = new ConcurrentHashMap<>();
        private final LongAdder published = new LongAdder();
        private final LongAdder taken = new LongAdder();
        private final LongAdder waitedOut = new LongAdder();

        Channel(String name) {
            this.name = name;
        }

        BlockingQueue<String> queueOf(String key) {
            return queues.computeIfAbsent(key, ignored -> new LinkedBlockingQueue<>());
        }

        void resetCounters() {
            published.reset();
            taken.reset();
            waitedOut.reset();
        }

        /** 供 {@link WaitTimeout} 用；只取这一个通道的数。 */
        RendezvousStat snapshot() {
            return new RendezvousStat(name, published.sum(), taken.sum(), waitedOut.sum());
        }
    }

    /** 取某个通道的快照（错误信息里要带上"当时这一路等了多少"）。 */
    RendezvousStat statOf(String channel) {
        Channel ch = channels.get(channel);
        return ch == null ? new RendezvousStat(channel, 0, 0, 0) : ch.snapshot();
    }

    /** 便于诊断：通道名 → 该通道各 key 队列的积压条数。 */
    Map<String, Map<String, Integer>> backlog() {
        Map<String, Map<String, Integer>> out = new LinkedHashMap<>();
        new java.util.TreeMap<>(channels).forEach((name, channel) -> {
            Map<String, Integer> perKey = new LinkedHashMap<>();
            new java.util.TreeMap<>(channel.queues).forEach(
                    (key, queue) -> perKey.put(key, queue.size()));
            out.put(name, perKey);
        });
        return out;
    }
}
