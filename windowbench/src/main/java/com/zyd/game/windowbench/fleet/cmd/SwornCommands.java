package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.windowbench.fleet.sworn.Backdoor;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;
import com.zyd.game.windowbench.fleet.sworn.SwornReadPath;
import com.zyd.game.windowbench.fleet.sworn.SwornTeamOps;

import java.util.List;
import java.util.Set;

/**
 * <b>Sworn（结义）模块</b>的业务原语。这是"业务原语该怎么写"的<b>示例</b>：
 * 每个原语都只是薄薄一层，把已经验证过的业务逻辑（在 {@code fleet.sworn} 的
 * {@link SwornTeamOps} / {@link SwornReadPath} / {@link Backdoor} 里）暴露给编排层。
 *
 * <h2>为什么业务原语必须复用 {@link SwornTeamOps}，而不是在这里重写一遍</h2>
 * 那些方法里沉淀的是<b>踩出来的</b>事实，不是随手写的步骤。举例（都在
 * {@link SwornTeamOps#createTeam} 里）：
 * <ul>
 *   <li>队名有<b>两条</b>拒绝路径（本服屏蔽词库 {@code 50005} 与微信文本检查 {@code 113}），
 *       只认一条会让另一个号"看起来像服务端不支持建队"；</li>
 *   <li>建队后要<b>等状态落地</b>（服务端是异步建的，响应只代表受理），
 *       不等就会读到 {@code 176005}；</li>
 *   <li>{@code 176004}（已在队中）要"先退掉残留再试<b>一次</b>"，
 *       无限重试会把真缺陷掩盖成偶发。</li>
 * </ul>
 * 在编排层重写一遍的结果是"XML 版和 Java 版行为不一样"，而两版都会跑通 ——
 * 于是同一个模块的两份数字再也无法互相解释。这就是"加原语"与"抄逻辑"的区别。
 *
 * <h2>扩展方式（未来别的模块照这个抄）</h2>
 * <ol>
 *   <li>把该模块要暴露的动作写成 {@link Simple} 的实例（描述文本 + 涉及的 cmd +
 *       要调的方法），它们都是无状态的；</li>
 *   <li>写一个 {@code register(CommandRegistry)}，把名字、一行说明、构造器注册进去；</li>
 *   <li>在 {@link CommandRegistry#builtin()} 里加一行调用。</li>
 * </ol>
 * 三步之外不需要改任何执行器代码。
 */
final class SwornCommands {

    private SwornCommands() {
    }

    /**
     * 把结义模块的全部原语注册进注册表。
     */
    static void register(CommandRegistry registry) {
        registry.register("sworn-prepare",
                "后门把账号养成到结义门槛（主公经验拉满 + 主线到 1#3），不计业务指标",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-prepare>");
                    return new Simple(
                            "后门养成结义前提（" + Backdoor.CMD_THING_ADD + " + "
                                    + Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS + "）",
                            List.of(Backdoor.CMD_THING_ADD, Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS),
                            Backdoor::prepareSworn);
                });

        registry.register("sworn-create-team",
                "建队（" + SwornProtocol.CMD_CREATE_TEAM + "）：自动换名重试、等业务开放、清理残留队伍",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-create-team>");
                    return new Simple("建队（含换名/等开放/清残留重试）",
                            List.of(SwornProtocol.CMD_CREATE_TEAM), SwornTeamOps::createTeam);
                });

        registry.register("sworn-await-usable",
                "等刚建的队对读接口生效（轮询 " + SwornProtocol.CMD_INFO + "，不计业务指标）",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-await-usable>");
                    return new Simple("等小队生效（轮询 " + SwornProtocol.CMD_INFO + "）",
                            List.of(SwornProtocol.CMD_INFO), SwornTeamOps::awaitTeamUsable);
                });

        registry.register("sworn-quit-team",
                "退队（" + SwornProtocol.CMD_QUIT_TEAM + "），计入业务指标",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-quit-team>");
                    return new Simple("退队", List.of(SwornProtocol.CMD_QUIT_TEAM),
                            SwornTeamOps::quitTeam);
                });

        registry.register("sworn-await-gone",
                "等退队真正生效（轮询 " + SwornProtocol.CMD_INFO + "，不计业务指标）",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-await-gone>");
                    return new Simple("等退队生效（轮询 " + SwornProtocol.CMD_INFO + "）",
                            List.of(SwornProtocol.CMD_INFO), SwornTeamOps::awaitTeamGone);
                });

        registry.register("sworn-burst",
                "连续补发 N 条轻读 " + SwornProtocol.CMD_INFO + "（提高请求密度）",
                SwornCommands::burst);

        registry.register("sworn-accept-join",
                "队长侧：轮询 " + SwornProtocol.CMD_JOIN_REQUESTS + " 等队友申请 → 同意（"
                        + SwornProtocol.CMD_ACCEPT_JOIN + "）；轮询不计指标，同意计入",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-accept-join>");
                    return new Simple("等队友申请并同意（" + SwornProtocol.CMD_JOIN_REQUESTS + " → "
                            + SwornProtocol.CMD_ACCEPT_JOIN + "）",
                            List.of(SwornProtocol.CMD_JOIN_REQUESTS, SwornProtocol.CMD_ACCEPT_JOIN),
                            SwornTeamOps::acceptJoinRequest);
                });

        registry.register("sworn-quit-team-if-any",
                "退队并等它落地，不在队里也不报错（队员加入别人之前清掉自己的残留队）",
                (r, node) -> {
                    requireNoAttributes(node, "<sworn-quit-team-if-any>");
                    return new Simple("清掉自己的残留队（不在队里也算成功）",
                            List.of(SwornProtocol.CMD_QUIT_TEAM, SwornProtocol.CMD_INFO),
                            SwornTeamOps::quitTeamIfAny);
                });
    }

    /**
     * 提高请求密度的原语：在重请求之后补一串轻读。
     * <p>
     * 为什么不用 {@code <repeat><send .../></repeat>} 代替它：{@code repeat} 已经能表达
     * 这件事，但写法有<b>前提</b>（玩家必须在小队里，否则 {@code 80_0} 回 {@code 176005}）
     * 与<b>口径</b>（这几条只压到读模型，一条消息都不会进 Actor 模块）。
     * 那些前提写在 {@link SwornReadPath#burstLightReads} 的注释里，抄进 XML 是抄不走的 ——
     * 所以这里保留一个具名原语，让"我用了突发"在计划里一眼可见。
     */
    private static Command burst(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), "<sworn-burst>", Set.of("times"));
        Attrs.rejectChildren(node, "<sworn-burst>");
        int times = Attrs.intOf(node.attributes(), "times", -1);
        if (times < 0) {
            throw new IllegalArgumentException("<sworn-burst> 必须给非负的 times");
        }
        return new Simple("补发 " + times + " 条轻读 " + SwornProtocol.CMD_INFO,
                List.of(SwornProtocol.CMD_INFO),
                player -> SwornReadPath.burstLightReads(player, times));
    }

    /** 结义模块里"不带属性"的原语共用这一条校验（带了属性说明是写错了）。 */
    private static void requireNoAttributes(Node node, String owner) {
        Attrs.rejectUnknown(node.attributes(), owner, Set.of());
        Attrs.rejectChildren(node, owner);
    }

    /**
     * 一个"只做一件事"的原语实现。
     * <p>
     * 做成通用的一个类型而不是六个 record：它们的差别只有"描述文本、涉及的 cmd、
     * 调哪个方法"三项，各写一个类型只会得到六份一模一样的样板。
     * 用 {@link Body} 把"调用哪个 {@code fleet.sworn} 方法"注入进来。
     *
     * @param description 计划与报告里的一行说明
     * @param cmds        本原语会发出的 cmd（供计划列出"这一轮压了哪些 cmd"）
     * @param body        真正做的事
     */
    private record Simple(String description, List<String> cmds, Body body) implements Command {

        @Override
        public void execute(CommandContext ctx) throws Exception {
            body.run(ctx.player());
        }

        @Override
        public String describe() {
            return description;
        }

        @Override
        public List<String> commands() {
            return cmds;
        }
    }

    /** 原语真正做的事：拿玩家会话对象，跑一段已验证的业务逻辑。 */
    @FunctionalInterface
    private interface Body {
        void run(VirtualPlayer player) throws Exception;
    }
}
