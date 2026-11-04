package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Set;

/**
 * 原语 {@code <take channel="teamId" into="teamId" key="${group}" timeoutMs="20000"/>}：
 * 从<b>跨玩家会合点</b>取一个同组发布的值，放进本玩家变量，<b>有界等待</b>。
 *
 * <h2>为什么 {@code timeoutMs} 是必填</h2>
 * 取用方要等的是"另一个玩家跑到某一步"，而那个玩家可能永远跑不到
 * （登录失败、建队被词库拒后重试耗尽、被业务拒绝带走）。
 * 给它一个默认值会掩盖这件事：作者不会去想"等多久算不合理"，
 * 而无限等下去的后果是<b>整轮压测静默卡死</b>（这个工程在"无上界等待"上吃过亏）。
 * 必填迫使作者写下自己的预期，也迫使报告能说清"等了多久才放弃"。
 * <p>
 * 取值建议：大于"发布方从登录到发布"的正常耗时（通常几秒），
 * 小于稳态窗口时长（否则等待会吃掉整个窗口）。示例编排里给的是 20 秒。
 *
 * <h2>等超时是"编排前提不成立"，不是服务端故障</h2>
 * 超时抛 {@link Rendezvous.WaitTimeout}，消息里带上通道、分组、已等时长与该通道的计数快照。
 * 它最终会让这个玩家"中途退出"，于是这一轮的负载不再是配置的量 ——
 * 报告会把它归到"编排前提不完整"（{@code setupDegraded}）而不是容量退化，
 * 因为两者的处理方向完全相反。
 *
 * <h2>记账</h2>
 * 本命令<b>不发任何协议请求</b>，不进吞吐与成功率（见 {@link PublishCommand} 的说明）。
 *
 * <h2>并发约定</h2>
 * 无状态；{@code Thread.sleep} 语义由 {@link java.util.concurrent.BlockingQueue#poll} 承担，
 * 只阻塞调用它的那个玩家线程（虚拟线程），不影响其它玩家。
 */
final class TakeCommand implements Command {

    private static final String OWNER = "<take>";
    private static final Set<String> KNOWN = Set.of("channel", "into", "key", "timeoutMs");

    private final String channel;
    private final String into;
    private final String keyTemplate;
    private final long timeoutMs;

    TakeCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        Attrs.rejectChildren(node, OWNER);
        this.channel = Attrs.require(node.attributes(), "channel", OWNER);
        this.into = Attrs.require(node.attributes(), "into", OWNER);
        this.keyTemplate = Attrs.optional(node.attributes(), "key", PublishCommand.DEFAULT_KEY);
        String raw = Attrs.optional(node.attributes(), "timeoutMs", null);
        if (raw == null) {
            throw new IllegalArgumentException(OWNER + " 必须给 timeoutMs（等待上限，毫秒）。"
                    + "不给上限的等待会让整轮压测静默卡死，所以这里不接受缺省值");
        }
        this.timeoutMs = Attrs.longOf(node.attributes(), "timeoutMs", -1);
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException(OWNER + " 的 timeoutMs 必须为正数，实际 " + timeoutMs);
        }
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        String channelName = ctx.resolve(channel);
        String key = ctx.resolve(keyTemplate);
        String value = ctx.rendezvous().take(channelName, key, timeoutMs);
        if (value == null) {
            throw timeout(ctx, channelName, key);
        }
        ctx.put(into, value);
    }

    /**
     * 等超时。消息里必须能回答三个问题：等的是什么、等了多久、以及"这一路总共等成什么样"。
     * <p>
     * 只写"取不到值"是没用的：读的人无法区分"这一组出了问题"（个别 leader 掉了）
     * 与"全都在等"（业务没开放 / 账号没养成）—— 这两者的处理方向完全不同。
     * 账号进日志不进消息的理由同 {@code SwornTeamOps.awaitTeamUsable}：
     * 报告用消息做去重键，带账号会让每个玩家都算一条新原因。
     */
    private Rendezvous.WaitTimeout timeout(CommandContext ctx, String channelName, String key) {
        var stat = ctx.rendezvous().statOf(channelName);
        String message = "等不到通道 " + channelName + " 上分组 " + key + " 的发布（已等 " + timeoutMs
                + "ms；本通道累计 发布 " + stat.published() + " / 取走 " + stat.taken()
                + " / 等超时 " + stat.waitedOut() + "）。"
                + "常见原因：同组另一方的玩家登录失败、建队/养成被业务拒绝、"
                + "或被队名词库拒后重试耗尽 —— 先看报告「失败原因」里有没有同组的行；"
                + "若这一路的「等超时」与玩家数同量级，则更可能是该服上业务没开放或账号没养成，"
                + "而不是个别玩家的问题。account=" + ctx.player().account();
        return new Rendezvous.WaitTimeout(message, stat);
    }

    @Override
    public String describe() {
        return "等待通道 " + channel + "（分组 " + keyTemplate + "，最多 " + timeoutMs
                + "ms）→ 变量 " + into;
    }

    @Override
    public List<String> commands() {
        return List.of();
    }
}
