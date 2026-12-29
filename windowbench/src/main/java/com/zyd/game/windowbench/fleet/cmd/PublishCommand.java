package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Set;

/**
 * 原语 {@code <publish channel="sharedId" value="${sharedId}" key="${group}"/>}：
 * 把本玩家算出来的值放进<b>跨玩家会合点</b>，供同组的另一个玩家取用。
 *
 * <h2>为什么"发布"必须是显式一步，而不是自动共享变量</h2>
 * 自动共享（例如把变量表变成全局的）会让"谁依赖谁"在 XML 里完全看不出来 ——
 * 而多玩家交互里最容易出的问题恰恰是依赖关系：B 用了 A 的值，但 A 那一刻还没算出来。
 * 显式发布让依赖变成可数、可报的东西（{@link Rendezvous#stats()}），
 * 于是"B 等不到 A"在报告里是<b>一个数</b>，而不是"B 偶尔失败"。
 *
 * <h2>{@code key} 决定谁能取到</h2>
 * 默认 {@code ${group}}（同组会合）。写死成别的值就是"抢单"模型，取舍见 {@link Rendezvous}。
 *
 * <h2>记账</h2>
 * 本命令<b>不发任何协议请求</b>（{@link #commands()} 返回空表），所以它不进吞吐、
 * 不进成功率。它是编排机制，不是玩家行为。
 *
 * <h2>并发约定</h2>
 * 无状态；写入只发生在共享的 {@link Rendezvous} 上（它自己保证线程安全）。
 */
final class PublishCommand implements Command {

    private static final String OWNER = "<publish>";
    private static final Set<String> KNOWN = Set.of("channel", "value", "key");

    /** {@code key} 缺省值：同组会合。写成字面量是为了与文档一致，执行时才解析。 */
    static final String DEFAULT_KEY = "${group}";

    private final String channel;
    private final String valueTemplate;
    private final String keyTemplate;

    PublishCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        Attrs.rejectChildren(node, OWNER);
        this.channel = Attrs.require(node.attributes(), "channel", OWNER);
        this.valueTemplate = Attrs.require(node.attributes(), "value", OWNER);
        this.keyTemplate = Attrs.optional(node.attributes(), "key", DEFAULT_KEY);
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        ctx.rendezvous().publish(
                ctx.resolve(channel), ctx.resolve(keyTemplate), ctx.resolve(valueTemplate));
    }

    @Override
    public String describe() {
        return "发布到通道 " + channel + "（分组 " + keyTemplate + "）：" + valueTemplate;
    }

    @Override
    public List<String> commands() {
        return List.of();
    }
}
