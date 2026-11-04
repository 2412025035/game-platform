package com.zyd.game.windowbench.fleet.cmd;

import java.util.List;
import java.util.Set;

/**
 * 原语 {@code <sleep millis="N"/>}：等待若干毫秒。
 *
 * <h2>它<b>不是</b>"模拟思考时间"</h2>
 * 本工程明令禁止用 sleep 模拟玩家思考：那只会降低压测强度、掩盖服务端的能力上限，
 * 而且让"吞吐"这个数字变成"脚本作者的耐心"的函数。要控制节奏请用舰队的
 * {@code --think} / {@code --stagger}（它们的作用是<b>全局统一</b>的，
 * 能写进报告并与其他轮次对齐）。
 * <p>
 * 它存在的唯一合法用途是<b>等协议可见性</b>：某些状态在响应回来之后还要过一小会儿
 * 才被其它接口看到（例如后门改主线进度与 {@code 80_2} 的开放判定之间）。
 * 那种情况下"等"是业务事实的一部分。
 *
 * <h2>但绝大多数时候你应该用 {@code retryOn} 而不是 {@code sleep}</h2>
 * 固定 sleep 的时长是猜的：太短会偶发失败（伪装成"服务端不稳定"），
 * 太长则白等（把窗口浪费掉）。{@code <send retryOn="..." retries="..." intervalMs="..."/>}
 * 表达的是"等到真的能过为止，最多等 N 次"，那才是这里想要的语义。
 * 所以本原语在计划里会照实打印出来，便于读报告的人发现"这一轮里有人靠 sleep 撑着"。
 *
 * <h2>并发约定</h2>
 * 无状态。{@link Thread#sleep} 作用在<b>调用它的那个玩家线程</b>上，
 * 不会阻塞其它玩家（虚拟线程，每个玩家一个）。
 */
final class SleepCommand implements Command {

    private static final String OWNER = "<sleep>";
    private static final Set<String> KNOWN = Set.of("millis");

    private final long millis;

    SleepCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        Attrs.rejectChildren(node, OWNER);
        this.millis = Attrs.longOf(node.attributes(), "millis", -1);
        if (millis < 0) {
            throw new IllegalArgumentException(OWNER + " 必须给非负的 millis");
        }
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        if (millis > 0) {
            Thread.sleep(millis);
        }
    }

    @Override
    public String describe() {
        return "等待 " + millis + "ms（等协议可见性，不是思考时间）";
    }

    @Override
    public List<String> commands() {
        return List.of();
    }
}
