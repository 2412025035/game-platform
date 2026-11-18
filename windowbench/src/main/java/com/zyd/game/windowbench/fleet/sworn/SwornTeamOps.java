package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.fleet.PlayerFleet;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.protobuf.support.ProtobufMessage;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * <b>结义小队操作</b>：建队 / 等生效 / 退队 / 等退队 / 同意加入 / 账号养成。
 *
 * <h2>为什么单独一个类</h2>
 * 这些方法里沉淀的是<b>踩出来的</b>事实，不是随手写的步骤。集中在一处有三个好处：
 * <ul>
 *   <li>脚本（{@code SwornReadScript} 等）与编排原语（{@code fleet.cmd.SwornCommands}）
 *       都调这里，于是"XML 版与 Java 版行为一致"是<b>结构保证</b>的，
 *       而不是靠两处各写一遍还指望它们不漂移；</li>
 *   <li>"等异步落地"的预算（下面那几组常量）只有一份，改一处就全生效；</li>
 *   <li>新人想知道"建队到底要考虑什么"，只需要读这一个文件。</li>
 * </ul>
 *
 * <h2>三条贯穿全类的约定</h2>
 * <ol>
 *   <li><b>异步操作必须等落地</b>：建队与退队在服务端都是异步的（走跨服 RMI 回调），
 *       响应只代表"受理"。不等就会在下一次操作上撞 {@code 176004} 或读到 {@code 176005}，
 *       而现象是"玩家掉队"—— 看起来像服务端坏了。</li>
 *   <li><b>等待走 {@code exchangeSetup}（不计业务指标）</b>：轮询次数由服务端状态可见性
 *       或队友进度决定，不是玩家行为。算进吞吐会让"服务端越慢、数字越好看"。
 *       超时/断连/协议错照样会记失败并抛出（那是连接真有问题）。</li>
 *   <li><b>只重试"等得到"的码</b>：{@code 176012}（前提还没生效）、{@code 176001}（跨服远端
 *       那一刻拿不到）、队名被拒。其它码重试多少次都一样，照实抛出去 ——
 *       重试一个看不懂的码会把真缺陷伪装成偶发。</li>
 * </ol>
 *
 * <h2>并发约定</h2>
 * 全部方法都是<b>无状态静态方法</b>，状态只在传进来的 {@link VirtualPlayer} 与
 * {@link PlayerFleet} 的计数里。每个玩家的这些方法调用都在它自己的线程上串行发生，
 * 所以这里不需要加锁（也不能加：加锁会把"两个玩家串了状态"这种缺陷藏起来）。
 */
public final class SwornTeamOps {

    private static final Logger LOG = BenchLog.of(SwornTeamOps.class);

    /**
     * 等"业务开放"生效的<b>轮询间隔</b>（毫秒）。
     */
    private static final long CREATE_TEAM_OPEN_WAIT_INTERVAL_MILLIS = 200;

    /**
     * 等"业务开放"生效的默认预算（毫秒）—— <b>压测运行期</b>用的那一档。
     * <p>
     * 为什么与一次性准备（{@code AccountQualifier.OPEN_WAIT_BUDGET_MILLIS} 的 60 秒）不同：
     * 这里等的是稳态/上场阶段里的玩家，等待发生在压测窗口内，等太久等于把窗口浪费掉；
     * 而一次性准备多等几十秒只影响准备耗时。两者是<b>两条不同的取舍</b>，
     * 不是"同一件事写了两份"—— 等待的<b>实现只有一处</b>
     * （{@link #awaitBusinessOpen(VirtualPlayer, long)}），预算由调用方按场景给。
     * <p>
     * <b>取值是量出来的，不是抄的（2026-09-23 正式服实测）</b>：`sworn-team-pair` 20 档
     * 各跑两轮，共 40 个账号，{@code awaitBusinessOpen} 打出的实测分布是
     * <b>两峰</b>——38 个账号<b>第一次轮询</b>就看到前提生效（等了 0ms），
     * 2 个账号<b>等满 10 秒也没生效</b>（`swpool-000604` / `swpool-000626`），
     * <b>中间一个都没有</b>。
     * <p>
     * 结论：这些账号不是"前提生效得慢"，而是"后门 {@code 999_4} 静默没落地"这个
     * <b>确定性缺陷</b>（机制见模块 copilot-instructions.md 六·一·二）。
     * 所以<b>把预算调大解决不了它</b>——等待只能买到"报错慢一点"。
     * 3 秒 = 原来的上界（15 × 200ms），保留它意味着"不比原来更容易掉队"，
     * 同时对实测的 0ms 滞后仍有 3 秒余量；而真正修好的是<b>报错方向</b>（见
     * {@link #awaitBusinessOpen} 与 {@link #awaitTeamGone}）。
     * <p>
     * <b>什么时候该调大</b>：日志里出现"业务开放生效：等了 N 次轮询"（N &gt; 1）时 ——
     * 那才是"前提生效得慢"的实测证据，按它出现的耗时定值。
     * 只出现"等满预算仍没生效"时，调大预算只会让报告晚一点说出同一句话。
     */
    public static final long OPEN_WAIT_BUDGET_MILLIS = 3_000L;

    /**
     * 建队后等它生效的重试次数与间隔。
     * <p>
     * 为什么必须等：{@code createSwornInfo} 里建队是
     * {@code processUserCreateSwornTeamAsync(...)} 异步做的，响应只代表"请求已被受理"。
     * 真实客户端也是等到服务端通知（或重试）才认为建好了。
     * 这是<b>依赖等待</b>，不是"用 sleep 模拟思考时间"（后者会伪装成服务端能力）。
     */
    private static final int CREATE_TEAM_SETTLE_ATTEMPTS = 10;
    private static final long CREATE_TEAM_SETTLE_INTERVAL_MILLIS = 200;

    /**
     * 队长侧"等队友申请"的轮询预算与间隔（合计 20 秒）。
     * <p>
     * 为什么给到 20 秒：队员要经历"登录 → 养成（后门）→ 清残留队 → 取队号 → 申请"，
     * 其中后门与建队的落地都有延迟；队友与队长的登录错峰也可能把它们拉开很远
     * （{@code --stagger} 大时尤其明显）。而编排层给 {@code <take>} 的等待上限
     * 与这个值应当同量级 —— 两边不等会掩盖真正的瓶颈（一个先放弃，另一个还在等）。
     * <p>
     * 代价：这一段等待发生在 {@code onLoggedIn} 里（占爬坡段，不占稳态窗口），
     * 所以拉长它不会摊薄吞吐，只会推迟稳态的起点。
     */
    private static final int ACCEPT_JOIN_WAIT_ATTEMPTS = 100;
    private static final long ACCEPT_JOIN_WAIT_INTERVAL_MILLIS = 200;

    /**
     * {@link SwornProtocol#CMD_ACCEPT_JOIN} 遇到 {@link SwornProtocol#PLEASE_TRY_LATE}
     * 时的重试次数与间隔（合计约 3 秒）。
     */
    private static final int ACCEPT_JOIN_RETRY_ATTEMPTS = 10;
    private static final long ACCEPT_JOIN_RETRY_INTERVAL_MILLIS = 300;

    private SwornTeamOps() {
    }

    /**
     * <b>有界地等"业务开放"生效</b>：轮询 {@code 80_0}，只要还回 {@code 176012}
     * （{@code BUSINESS_NOT_OPEN}）就继续等；一旦返回<b>别的</b>码就立刻返回。
     * <p>
     * <b>为什么需要它（这是 2026-09-23 在正式服抓到的一个真缺陷的修法）</b>：
     * 后门（{@code 999_0} 加主公经验、{@code 999_4} 跳主线）的<b>响应回来了</b>，
     * 不代表服务端的<b>业务开放判定</b>已经看得到它。而
     * {@code SwornHandler.getSwornInfo}（{@code 80_0}）<b>先查业务开放，不开放就直接返回</b>——
     * 所以 {@code 176012} <b>根本不反映"在不在队里"</b>。
     * <p>
     * 踩到的后果：{@code awaitTeamGone} 只认 {@code 176005}，于是它把 {@code 176012}
     * 当成"退队还没落地"一直等到预算用尽，再抛出一条把人引向
     * {@code 176013} / {@code USER_ALREADY_IN_TEAM} 的报错 —— <b>方向完全错了</b>
     * （真正的问题是"这个号的养成在服务端还没生效"）。实测 20 档多玩家交互里
     * 2 个队员因此掉队，同组的 2 个队长又白等 20 秒，4 个玩家一起退出。
     * <p>
     * <b>为什么判定是"不等于 176012"而不是"等于某个成功码"</b>：业务开放之后
     * {@code 80_0} 的合法返回码至少有两个 —— {@code 1}（在队里）与 {@code 176005}（不在队里）。
     * 要求"等于 1"会把"不在队里"也当成"还没开放"，于是这里永远等不到、每次都抛，
     * 比原来的缺陷更难查。所以判据是<b>排除法</b>：只要不再是"业务未开放"，前提就算可见了。
     * <p>
     * <b>轮询为什么走 {@code exchangeSetup}</b>：它是准备动作，不是业务请求 ——
     * 记进吞吐或成功率都会失真（理由同 {@link #awaitTeamUsable}）。
     * <p>
     * <b>实测口径（这一段是给"定预算"用的）</b>：真的等过（超过 1 次轮询）就打一条 INFO，
     * 带上<b>实际轮询次数与实际耗时</b> —— 否则"预算该给多少"只能靠猜。
     * 要复核就 {@code Select-String '业务开放生效' <压测输出>}。
     *
     * @param player 已登录的虚拟玩家
     */
    public static void awaitBusinessOpen(VirtualPlayer player) throws Exception {
        awaitBusinessOpen(player, OPEN_WAIT_BUDGET_MILLIS);
    }

    /**
     * 同上，但预算由调用方给（一次性准备用 60 秒，压测运行期用默认值）。
     *
     * @param player       已登录的虚拟玩家
     * @param budgetMillis 预算；用尽后抛"养成没生效"，<b>不</b>静默跳过
     */
    public static void awaitBusinessOpen(VirtualPlayer player, long budgetMillis) throws Exception {
        long startedAt = System.currentTimeMillis();
        long deadline = startedAt + budgetMillis;
        int polls = 0;
        while (true) {
            polls++;
            ProtobufMessage response = player.exchangeSetup(SwornProtocol.CMD_INFO, null);
            int lastResult = response.getInt(SwornProtocol.FIELD_RESULT);
            if (lastResult != SwornProtocol.BUSINESS_NOT_OPEN) {
                if (polls > 1) {
                    LOG.info("业务开放生效：等了 {} 次轮询 / {}ms（返回码 {}，account={}）",
                            polls, System.currentTimeMillis() - startedAt, lastResult, player.account());
                }
                return;
            }
            if (System.currentTimeMillis() >= deadline) {
                long waited = System.currentTimeMillis() - startedAt;
                LOG.warn("业务开放等满预算仍没生效：{} 次轮询 / {}ms（预算 {}ms，account={}）",
                        polls, waited, budgetMillis, player.account());
                // 账号只进日志、不进异常消息：FleetMetrics 用异常消息做去重键，
                // 消息里带 account 会让每个玩家都算一条新原因（实测 20 玩家刷出 20 条
                // 一模一样的行），而真正要看的"哪个成因"反而被淹没。
                throw new IllegalStateException("后门养成没生效：等了 " + polls + " 次轮询（每次 "
                        + CREATE_TEAM_OPEN_WAIT_INTERVAL_MILLIS + "ms，共 " + waited + "ms，预算 "
                        + budgetMillis + "ms）仍拿到 " + SwornProtocol.BUSINESS_NOT_OPEN
                        + "（BUSINESS_NOT_OPEN）—— 这说明这个账号的养成（后门 "
                        + Backdoor.CMD_THING_ADD + " + " + Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS
                        + "）在服务端的业务开放判定里还没生效。"
                        + "注意 " + SwornProtocol.BUSINESS_NOT_OPEN + " 不反映「在不在队里」"
                        + "（getSwornInfo 先查业务开放、不开放就直接返回），所以这不是退队的问题，"
                        + "先查服务端为什么后门没落地"
                        + "（见模块 copilot-instructions.md 六·一·二）");
            }
            Thread.sleep(CREATE_TEAM_OPEN_WAIT_INTERVAL_MILLIS);
        }
    }

    /**
     * <b>建队</b>。处理两种可重试的拒绝：队名被拒（换名字）、业务尚未开放（等前提生效）。
     * <p>
     * 为什么要重试而不是一开始就取个"干净"的名字：服务端词库有 5.5 万条，里面还有单字符条目
     * （{@code v} / {@code q} / {@code X} …），没法在压测端静态避开；换名重试是唯一稳的做法。
     * 重试次数有上限，用尽后抛出的是服务端的真实返回码 —— 报告会照实写成前提类退化，
     * 而不是被吞掉。
     * <p>
     * <b>重试耗尽时会把这一轮试过的名字打到日志</b>：光有返回码 {@code 50005} 无法判断
     * "是偶发命中长词条"还是"生成器本身有问题"。实测就吃过这个亏 —— 当时只有返回码，
     * 从服务端日志反查才发现 15 个候选名<b>全部</b>以 {@code 7oo} 结尾，
     * 才定位到"盐只影响低位、后缀换不掉"（见 {@link TeamNameGenerator#teamNameOf(String, int)}）。
     * <p>
     * <b>为什么要等 {@code 176012}</b>：{@code SwornReadyScript} 先发后门
     * （{@code 999_0} 加主公经验、{@code 999_4} 跳主线），再发建队。实测这条链路的
     * "后门效果可见"有延迟 —— 30 个玩家并发时每次都有 2~4 个玩家在建队上收到
     * {@code 176012}（{@code BUSINESS_NOT_OPEN}，即 {@code LevelOpen majestyLevel>=12} /
     * {@code ChapterOpen mainFbProgress>=1#3} 还没生效），于是中途退出、整档被判成"前提类退化"，
     * 扫描因此停在 30 档拿不到真实承载量。
     * <p>
     * 这个延迟<b>不是</b>压测端能消除的（后门响应已经回来了，但服务端侧的状态还没被
     * 业务开放判定看到）。所以这里只做一件压测端该做的事：<b>有界地等前提生效，而不是把
     * "还没生效"当成"没有这个功能"</b> —— 等的方式是 {@link #awaitBusinessOpen(VirtualPlayer)}，
     * 预算只有<b>一处</b>定义（这里原来的内联 15 × 200ms 已经删掉，改调那个方法）。
     * <p>
     * 对 {@code 176012} 有界重试、对 {@link SwornProtocol#ALREADY_IN_TEAM} 做一次
     * "退掉残留队伍再试"，其余码<b>不</b>重试：重试一个看不懂的码会把真缺陷伪装成偶发。
     * <p>
     * {@code 176004} 那一支是 2026-09-22 补上的：{@code SwornReadScript} /
     * {@code SwornReadyScript} 建队后不退队，而账号池复用账号 ——
     * 同一批号再跑时建队必然撞它（实测 500 档掉队 200 人）。
     * 这与"服务端拒绝"是两回事，所以要先退掉残留再试一次。
     *
     * @param player 已登录的虚拟玩家
     */
    public static void createTeam(VirtualPlayer player) throws Exception {
        StringBuilder tried = new StringBuilder();
        boolean cleanedLeftover = false;
        boolean waitedForOpen = false;
        for (int salt = 0; ; ) {
            String name = TeamNameGenerator.teamNameOf(player, salt);
            if (tried.length() > 0) {
                tried.append(", ");
            }
            tried.append(name);
            try {
                player.exchangeExpect(SwornProtocol.CMD_CREATE_TEAM,
                        request -> request.putString("teamName", name),
                        SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
                return;
            } catch (VirtualPlayer.BusinessRejectedException e) {
                if (e.resultConst() == SwornProtocol.ALREADY_IN_TEAM && !cleanedLeftover) {
                    // 上一轮（sworn-read / sworn-ready）留下的队伍。清理只做一次：
                    // 清了还回 176004 说明是别的原因（例如两个玩家拿到同一个号），
                    // 那种情况必须照实抛出来，不能靠无限重试掩盖。
                    cleanedLeftover = true;
                    player.exchangeSetup(SwornProtocol.CMD_QUIT_TEAM, null);
                    awaitTeamGone(player);
                    continue;   // 名字没被拒，不换名字
                }
                if (e.resultConst() == SwornProtocol.BUSINESS_NOT_OPEN) {
                    // 前提还没生效：交给 awaitBusinessOpen 有界地等（预算只有一处定义）。
                    // 只等一次 —— 等完（= 业务开放判定已经看得到养成）再试一次建队；
                    // 若还回 176012，那就不是"还没生效"，照实抛出比继续等更有用。
                    if (waitedForOpen) {
                        throw e;
                    }
                    waitedForOpen = true;
                    awaitBusinessOpen(player);
                    continue;   // 不换名字：这次拒绝与名字无关
                }
                if (!TeamNameGenerator.isNameRejected(e.resultConst())) {
                    throw e;
                }
                if (salt + 1 >= TeamNameGenerator.NAME_ATTEMPTS) {
                    LOG.warn("队名 {} 次全被词库拒（account={}），试过：{}",
                            TeamNameGenerator.NAME_ATTEMPTS, player.account(), tried);
                    throw e;
                }
                salt++;
            }
        }
    }

    /**
     * 等"刚建的队"对读接口生效。
     * <p>
     * 服务端建队是异步的（{@code processUserCreateSwornTeamAsync}），响应只代表请求被受理，
     * 所以紧接着读仍可能回 {@code 176005}。只对这个码重试；其它码（业务未开放、创建条件不满足、
     * 连不上结义服）重试多少次都一样，立刻抛出去，让报告显示真实原因。
     * <p>
     * 重试耗尽的处理：抛出带返回码的异常 —— 本轮会被判成前提类退化并带上返回码，
     * 这是正确的：此时玩家确实读不到结义数据，把它的失败算进"承载量"才是错的。
     * <p>
     * <b>为什么轮询不计业务指标</b>：之前用 {@code exchangeExpect}，于是等待期间的每一次
     * {@code 176005} 都被记成一次<b>业务失败</b>。实测 {@code SwornWriteScript}
     * （稳态每轮都要建队）5 玩家 15 秒就产出 37 次"业务失败"，业务成功率被压到 83.2% ——
     * 而那些 {@code 176005} 全是<b>预期内</b>的等待。判据：等待里的返回码是"脚本在等"，
     * 不是"服务端做错了"，把它算进失败率就是用脚本的口径污染服务端的能力。
     * 失败仍然可见：重试耗尽照旧抛异常。
     * <p>
     * <b>2026-09-22 进一步改成 {@code exchangeSetup}</b>：只"不校验返回码"还不够 ——
     * {@code exchange} 会把每次轮询记成一次<b>业务请求 + 传输成功</b>，
     * 于是"服务端越慢、吞吐越高"。{@code exchangeSetup} 走准备阶段口径，
     * 既不进吞吐也不进成功率。同一口径适用于 {@link #awaitTeamGone}、
     * {@link #acceptJoinRequest} 的轮询与 {@code fleet.cmd} 的重试探测。
     * <p>
     * <b>这个 176005 现在是"读太早"，不是"永远读不到"</b>（2026-09-29 复核）。
     * <p>
     * 历史：2026-09-20 定案过一次"重试调大解决不了本服的问题" —— 当时跨服的
     * {@code SwornGlobalRMIServiceImpl.processUserCreateSwornTeamAsync} <b>从不调用</b>
     * {@code notifySwornTeamCreated}（全仓零调用点），主服侧 {@code Majesty.swornTeamId}
     * 恒为 0，{@code 176005} 是恒定的。证据见
     * {@code platform-results/2026-09-20_130000-server-defect-sworn-create-no-notify/README.md}。
     * <p>
     * <b>那个缺陷已经修好</b>：{@code SwornGlobalRMIServiceImpl:232} 现在会回调
     * {@code notifySwornTeamCreated}。2026-09-29 00:38 单玩家实测（账号 {@code swprobe1}、
     * userId 17000450）：建队后主服 debug 日志出现
     * {@code cmd=80_A ... "teamId":"161" ... "swornTeamId":"161"} —— 队伍真的建成了，
     * 第二次读就读到了。所以本方法的重试现在是<b>生效</b>的。
     * <p>
     * 判据仍然是"那个回调有没有调用点"（{@code grep -n notifySwornTeamCreated}），
     * 而不是"等了多久" —— 但结论要按当前代码复核，不要沿用 09-20 的旧结论。
     *
     * @param player 刚建过队的玩家
     */
    public static void awaitTeamUsable(VirtualPlayer player) throws Exception {
        int lastResult = 0;
        for (int attempt = 1; attempt <= CREATE_TEAM_SETTLE_ATTEMPTS; attempt++) {
            ProtobufMessage response = player.exchangeSetup(SwornProtocol.CMD_INFO, null);
            lastResult = response.getInt(SwornProtocol.FIELD_RESULT);
            if (lastResult == SwornProtocol.RESULT_OK) {
                return;
            }
            // 两个码都表示"还没生效"，都值得等：
            //   176005 USER_NOT_IN_TEAM —— swornTeamId 还没被跨服回调写上（建队刚被受理）；
            //   176013 SWORN_TEAM_NOT_EXISTS —— swornTeamId 已经写上了，但队伍对象在
            //          SwornTeamInfos 里还看不到（回调写入与队伍对象注册之间的窗口）。
            // 第二个码是 2026-09-22 才看得见的：在那之前同一状态会在服务端抛 NPE、
            // 一个字节都不回，客户端只能等满 10 秒超时 —— 现象一样是掉队，但看不到原因。
            // 其它返回码（业务未开放、创建条件不满足、连不上结义服）重试多少次都一样，
            // 立刻抛出去让报告显示真实原因。
            if (lastResult != SwornProtocol.USER_NOT_IN_TEAM
                    && lastResult != SwornProtocol.TEAM_NOT_EXISTS) {
                LOG.warn("等待小队生效时拿到非预期返回码 {}（cmd={}，account={}）",
                        lastResult, SwornProtocol.CMD_INFO, player.account());
                throw new IllegalStateException("等待小队生效时拿到非预期返回码 " + lastResult
                        + "（cmd=" + SwornProtocol.CMD_INFO + "）");
            }
            Thread.sleep(CREATE_TEAM_SETTLE_INTERVAL_MILLIS);
        }
        // 用尽后照旧抛错：此时玩家确实读不到结义数据，本轮该被判成前提类退化。
        // 账号只进日志、不进异常消息：FleetMetrics 用异常消息做去重键，消息里带 account
        // 会让每个玩家都算一条新原因（实测 20 玩家刷出 20 条一模一样的行），
        // 而真正要看的"哪个 cmd / 哪个成因"反而被淹没。
        LOG.warn("建队后等 {} 次（每次 {}ms）仍没拿到成功码，最后一次返回码={}，account={}",
                CREATE_TEAM_SETTLE_ATTEMPTS, CREATE_TEAM_SETTLE_INTERVAL_MILLIS,
                lastResult, player.account());
        throw new IllegalStateException("建队后等了 " + CREATE_TEAM_SETTLE_ATTEMPTS + " 次（每次 "
                + CREATE_TEAM_SETTLE_INTERVAL_MILLIS + "ms）仍读不到小队，最后一次返回码=" + lastResult
                + "（" + SwornProtocol.USER_NOT_IN_TEAM + "=USER_NOT_IN_TEAM，"
                + SwornProtocol.TEAM_NOT_EXISTS + "=SWORN_TEAM_NOT_EXISTS），小队没有挂到玩家身上。"
                + "若所有玩家都这样，先看服务端 error 日志里有没有 "
                + "Can't find method ... processUserCreateSwornTeamAsync —— "
                + "那说明主服 RMI 连到了远端跨服（版本不一致），建队永远不会落地，"
                + "不是压测端或脚本的问题（见模块 copilot-instructions.md 二·六）");
    }

    /**
     * 退出结义小队（打到 {@code sworn_team}，并经跨服打到 {@code sworn_global}）。
     * <p>
     * 计入 BUSINESS：它是稳态循环的一部分（与建队成对），吞吐与延迟都该进统计。
     */
    public static void quitTeam(VirtualPlayer player) throws Exception {
        player.exchangeExpect(SwornProtocol.CMD_QUIT_TEAM, null,
                SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
    }

    /**
     * 等"退队"真正生效。
     * <p>
     * 为什么必须等：{@link #quitTeam} 的响应是在 {@code planQuit(...)} 的 future 完成、
     * 并且调过跨服的 {@code processUserQuitSwornTeamAsync} 之后才发出的，但主服侧的
     * {@code Majesty.swornTeamId} 归零是<b>经 RMI 回调</b>写入的，仍可能晚于响应。
     * 不等的话下一次建队会拿到 {@code USER_ALREADY_IN_TEAM}，稳态循环直接断掉。
     * <p>
     * 判定用 {@code 80_0} 的返回码而不是 {@code 80_4}/{@code 80_16}：只有 {@code getSwornInfo}
     * 在"不在小队"时明确回 {@code 176005}，另外两条在那种情况下的返回码不固定。
     * <p>
     * 走 {@code exchangeSetup}（不计指标）而不是 {@code exchangeExpect}：
     * 等待期间读到 {@code 176005} 是<b>预期内</b>的（正是我们要等的状态）。
     * 用它而不是 {@code exchange} 的额外理由见 {@link #awaitTeamUsable} ——
     * 轮询不该进吞吐。
     * <p>
     * <b>{@code 176012} 必须单独处理（2026-09-23 正式服实测到的误导性报错）</b>：
     * {@code getSwornInfo} 先查业务开放，不开放就直接返回，所以 {@code 176012}
     * <b>根本不反映"在不在队里"</b>。原来的写法把它当"还没落地"一直等，用尽后抛出
     * "退队没落地 + 去查 176013 / USER_ALREADY_IN_TEAM" —— <b>方向完全错了</b>。
     * 现在遇到它就交给 {@link #awaitBusinessOpen(VirtualPlayer)}（有界），
     * 等不到时抛出的是"后门养成没生效"，等到了再回来看退队。
     */
    public static void awaitTeamGone(VirtualPlayer player) throws Exception {
        int lastResult = 0;
        boolean waitedForOpen = false;
        for (int attempt = 1; attempt <= CREATE_TEAM_SETTLE_ATTEMPTS; attempt++) {
            ProtobufMessage response = player.exchangeSetup(SwornProtocol.CMD_INFO, null);
            lastResult = response.getInt(SwornProtocol.FIELD_RESULT);
            if (lastResult == SwornProtocol.USER_NOT_IN_TEAM) {
                return;
            }
            if (lastResult == SwornProtocol.BUSINESS_NOT_OPEN && !waitedForOpen) {
                // 前提还没生效：先有界地等它生效（等不到会抛"养成没生效"，那才是真因），
                // 然后回来继续等退队落地。只等一次，避免在"业务开放反复不可见"时
                // 把每一轮都拖满一个预算。
                waitedForOpen = true;
                awaitBusinessOpen(player);
                continue;   // 不 sleep：awaitBusinessOpen 内部已经等过了
            }
            Thread.sleep(CREATE_TEAM_SETTLE_INTERVAL_MILLIS);
        }
        // 账号进日志不进消息，理由同 awaitTeamUsable（去重键必须跨玩家稳定）。
        LOG.warn("退队后等 {} 次（每次 {}ms）仍没拿到 {}，最后一次返回码={}，account={}",
                CREATE_TEAM_SETTLE_ATTEMPTS, CREATE_TEAM_SETTLE_INTERVAL_MILLIS,
                SwornProtocol.USER_NOT_IN_TEAM, lastResult, player.account());
        // 把最后一次的返回码带进消息，并按码<b>分流</b>：这三种情况的含义完全不同，
        // 不带返回码时它们在报告里长得一模一样，排查的人只能靠猜
        // （这个坑在 80_0 还是 NPE 的时候表现为 10 秒超时，根本看不到码）。
        String meaning;
        if (lastResult == SwornProtocol.BUSINESS_NOT_OPEN) {
            // 走到这里说明 awaitBusinessOpen 已经等到过"业务开放可见"，之后又变成了不可见。
            meaning = "返回码 " + SwornProtocol.BUSINESS_NOT_OPEN + "（BUSINESS_NOT_OPEN）说明"
                    + "「业务开放」判定又变成了不可见 —— 这不是退队没落地，"
                    + "先查这个号的养成在服务端为什么反复失效";
        } else if (lastResult == SwornProtocol.TEAM_NOT_EXISTS) {
            meaning = "返回码 " + SwornProtocol.TEAM_NOT_EXISTS + "（SWORN_TEAM_NOT_EXISTS）说明"
                    + "队伍对象已消失但 swornTeamId 没归零，下一次建队会拿到 USER_ALREADY_IN_TEAM";
        } else {
            meaning = "返回码 " + lastResult + " 既不是成功也不是上面两种，说明队伍还在、退队没生效";
        }
        throw new IllegalStateException("退队后等了 " + CREATE_TEAM_SETTLE_ATTEMPTS + " 次（每次 "
                + CREATE_TEAM_SETTLE_INTERVAL_MILLIS + "ms）仍没读到 " + SwornProtocol.USER_NOT_IN_TEAM
                + "（USER_NOT_IN_TEAM），最后一次返回码=" + lastResult + "；" + meaning);
    }

    /**
     * 退队，但<b>不在队里也无所谓</b>（幂等清理）。
     * <p>
     * 与 {@link #quitTeam} 的区别：那个用 {@code exchangeExpect} 校验成功码，
     * 所以"本来就不在队里"会被当成失败抛出。而多玩家交互里队员必须<b>先清掉自己的残留队</b>
     * （上一次跑留下的 2 人队会让申请加入拿到 {@code 176004}），
     * 而"本来就没队"是完全正常的状态 —— 那种情况下不该报错。
     * <p>
     * 仍然<b>必须等它落地</b>：退队是异步的（{@code swornTeamId} 经 RMI 回调归零），
     * 不等就申请等于没清。走 {@code exchangeSetup}（不计指标）的理由同
     * {@link #qualifyAccount} 里的清理：这是准备动作，且"不在队里"的拒绝是预期内的。
     */
    public static void quitTeamIfAny(VirtualPlayer player) throws Exception {
        player.exchangeSetup(SwornProtocol.CMD_QUIT_TEAM, null);
        awaitTeamGone(player);
    }

    /**
     * <b>队长侧</b>：等队友的申请，然后同意。
     * <p>
     * 两步的原因（服务端就是这么设计的）：申请列表是<b>拉</b>出来的
     * （{@link SwornProtocol#CMD_JOIN_REQUESTS}），而同意要带上"申请人的 userId"
     * （{@link SwornProtocol#CMD_ACCEPT_JOIN}）。压测端不处理服务端推送
     * （{@code 80_C NotifyRequestJoinTeamResp}），所以只能轮询 —— 这与真实客户端
     * "收到推送就点同意"等价，只是把事件换成了轮询。
     * <p>
     * <b>为什么要轮询而不是发一次就完</b>：队友与队长的进度是异步的（各自登录、各自建队/养成），
     * 队长跑到这一步时队友很可能还没申请。发一次就判失败会让"交互"变成"竞态"——
     * 而那类失败是随机的，会以"偶发掉队"的形式污染每一档的结论。
     * <p>
     * <b>轮询走 {@code exchangeSetup}（不计业务指标）</b>：轮询次数由队友的进度决定，
     * 不是玩家行为 —— 把它算进吞吐会让"队友越慢、吞吐越高"。而同意那一条
     * 是真实业务请求，照常计入。
     *
     * @param player 已在小队里、且是该队队长的玩家
     */
    public static void acceptJoinRequest(VirtualPlayer player) throws Exception {
        long requestUserId = awaitJoinRequest(player);
        for (int attempt = 1; ; attempt++) {
            try {
                player.exchangeExpect(SwornProtocol.CMD_ACCEPT_JOIN,
                        request -> request.putLong(SwornProtocol.FIELD_REQUEST_USER_ID, requestUserId),
                        SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
                return;
            } catch (VirtualPlayer.BusinessRejectedException e) {
                // 只有 176001 值得重试：它表示"跨服远端那一刻拿不到"，等一下就好。
                // 别的码（不是队长 / 队没了 / 记录不存在）重试多少次都一样，
                // 照实抛出去，让报告显示真实原因。
                if (e.resultConst() != SwornProtocol.PLEASE_TRY_LATE
                        || attempt >= ACCEPT_JOIN_RETRY_ATTEMPTS) {
                    throw e;
                }
                LOG.warn("同意加入时跨服远端拿不到（{}），{}ms 后重试第 {} 次（account={}）",
                        SwornProtocol.PLEASE_TRY_LATE, ACCEPT_JOIN_RETRY_INTERVAL_MILLIS, attempt,
                        player.account());
                Thread.sleep(ACCEPT_JOIN_RETRY_INTERVAL_MILLIS);
            }
        }
    }

    /**
     * 轮询申请列表直到出现一条申请，返回申请人的 userId。
     * <p>
     * <b>判据是"列表非空"，不能用 {@code hasValue}</b>（2026-09-22 实测踩到）：
     * {@code requestRecordList} 是 <b>repeated</b> 字段，而 protobuf 的
     * {@code hasField} 只对 singular 字段合法 —— 对它调用会直接抛
     * {@code IllegalArgumentException: hasField() can only be called on non-repeated fields.}
     * （不是返回 false）。这个异常会把整个玩家带走，而它在报告里的长相是
     * "一个看不懂的 IllegalArgumentException"，与"队友还没申请"完全不像。
     * <p>
     * 所以"没人申请"在这里的正确读法是 {@code getList(...).isEmpty()}：
     * repeated 字段没被赋值时读出来就是空列表（"字段在不在"这个区分对它本来就不存在）。
     * 注意这与 {@link SwornProtocol#CMD_RECOMMEND} 那处的
     * {@code exchangeExpectIfPresent} 不冲突：那里的 {@code resultConst} 是
     * <b>singular</b> 字段，{@code hasValue} 合法。
     */
    private static long awaitJoinRequest(VirtualPlayer player) throws Exception {
        int lastResult = 0;
        for (int attempt = 1; attempt <= ACCEPT_JOIN_WAIT_ATTEMPTS; attempt++) {
            ProtobufMessage response = player.exchangeSetup(
                    SwornProtocol.CMD_JOIN_REQUESTS, null);
            lastResult = response.getInt(SwornProtocol.FIELD_RESULT);
            if (lastResult != SwornProtocol.RESULT_OK) {
                // 176007（不是队长）说明角色分错了 —— 那是编排问题，等下去不会变。
                // 176005 / 176013 说明队伍还没挂上或已经没了，同样不该在这里等：
                // 这一步的前置是"刚建好队且自己是队长"，前置不成立就该照实报出来。
                // 账号进日志不进消息，理由同 awaitTeamUsable（报告用消息做去重键）。
                LOG.warn("拉申请列表拿到非预期返回码 {}（cmd={}，account={}）",
                        lastResult, SwornProtocol.CMD_JOIN_REQUESTS, player.account());
                throw new IllegalStateException("拉申请列表拿到非预期返回码 " + lastResult
                        + "（cmd=" + SwornProtocol.CMD_JOIN_REQUESTS + "）。"
                        + SwornProtocol.NOT_TEAM_MASTER + "=USER_NOT_TEAM_MASTER 说明这个玩家不是队长"
                        + "（角色分错了，检查 <group> 与建队那一步是不是同一个角色）");
            }
            List<ProtobufMessage> records = response.getList(SwornProtocol.FIELD_JOIN_REQUESTS);
            if (records != null && !records.isEmpty()) {
                long requestUserId = records.get(0).getLong(SwornProtocol.FIELD_REQUEST_USER_ID);
                if (requestUserId == 0) {
                    // 有记录但 userId 是 0：说明字段名拼错或报文形状变了。
                    // 静默往下走会带着 0 去发同意，服务端只会回"记录不存在"，
                    // 而真正的原因（字段读不到）就再也看不到了。
                    throw new IllegalStateException("申请列表里有记录，但 "
                            + SwornProtocol.FIELD_REQUEST_USER_ID + " 读出来是 0（cmd="
                            + SwornProtocol.CMD_JOIN_REQUESTS + "）");
                }
                return requestUserId;
            }
            Thread.sleep(ACCEPT_JOIN_WAIT_INTERVAL_MILLIS);
        }
        // 账号进日志不进消息，理由同 awaitTeamUsable。
        LOG.warn("等了 {} 次（每次 {}ms）仍没有队友申请，最后一次返回码={}，account={}",
                ACCEPT_JOIN_WAIT_ATTEMPTS, ACCEPT_JOIN_WAIT_INTERVAL_MILLIS, lastResult,
                player.account());
        throw new IllegalStateException("等了 " + ACCEPT_JOIN_WAIT_ATTEMPTS + " 次（每次 "
                + ACCEPT_JOIN_WAIT_INTERVAL_MILLIS + "ms，合计 "
                + (ACCEPT_JOIN_WAIT_ATTEMPTS * ACCEPT_JOIN_WAIT_INTERVAL_MILLIS / 1000)
                + "s）仍没有队友申请（cmd=" + SwornProtocol.CMD_JOIN_REQUESTS
                + "，最后一次返回码=" + lastResult
                + "）。最常见的原因是<b>队友那一侧没跑到申请那一步</b>："
                + "它登录失败、养成失败、或取队号超时；也可能是队友已经申请过（"
                + "176016 ALREADY_REQUEST_JOIN_SWORN_TEAM）而上一轮的申请记录还在。"
                + "看报告的「多玩家交互」块与「失败原因」来区分这两种");
    }

    /**
     * 把一个账号<b>一次性养成</b>到"结义前提已生效、且当前不在队里"，然后返回。
     * <p>
     * <b>为什么要有它（从根上消掉 {@code 176012}）</b>：后门（{@code 999_0} 加主公经验、
     * {@code 999_4} 跳主线）的响应回来了，不代表<b>业务开放判定</b>已经能看到它 ——
     * 实测 30 个玩家并发时每次都有 2~4 个在建队上收到
     * {@code 176012 BUSINESS_NOT_OPEN}，60 个玩家时更差（实测中途退出 13/21 人）。
     * 那条等待只能"有界地等"，而压测窗口里等就是在浪费窗口。
     * <p>
     * 所以把"等前提生效"挪到<b>压测之前的一次性准备</b>里：养成完就验证前提真的生效了
     * （建队成功 = 前提生效），然后退队把账号留在干净状态。
     * 之后压测用 {@code SwornReadScript}（<b>不走后门</b>）就不会再撞 176012。
     * <p>
     * <b>为什么最后一定要退队</b>：压测脚本的 {@code onLoggedIn} 会建队，
     * 而账号若还留在队里，建队会拿到 {@code USER_ALREADY_IN_TEAM}，
     * 于是每个玩家都在第一轮就退出 —— 那又是一个"看起来像服务端坏了"的前提问题。
     *
     * @param player           已登录的虚拟玩家
     * @param openWaitBudgetMs 等"业务开放"生效的预算；用尽后抛真实返回码，不静默跳过
     */
    public static void qualifyAccount(VirtualPlayer player, long openWaitBudgetMs) throws Exception {
        Backdoor.prepareSworn(player);
        // 先清场：上一次准备/压测跑到一半挂掉时账号可能还留在队里，那样建队会拿到
        // 176004 USER_ALREADY_IN_TEAM（实测 60 个号里绝大多数都是这个）。
        // 只发不校验（不在队里时必然被拒，返回码不固定），但**必须等它落地** ——
        // 退队是异步的（swornTeamId 经 RMI 回调归零），不等就建队等于没清。
        // 走 exchangeSetup（不计指标）而不是 exchange：这里的拒绝是预期内的
        // （账号本来可能就不在队里），把它记成一次业务成功/失败都是失真。
        player.exchangeSetup(SwornProtocol.CMD_QUIT_TEAM, null);
        awaitTeamGone(player);
        // 等"业务开放"真的生效，再建队 —— 后门的响应回来 ≠ 业务开放判定看得到它。
        // 预算由调用方给（一次性准备，宁可慢）；等待的实现与压测运行期共用同一处
        // （SwornTeamOps#awaitBusinessOpen），所以这里不再内联一份重试循环。
        awaitBusinessOpen(player, openWaitBudgetMs);
        for (int attempt = 1; ; attempt++) {
            String name = TeamNameGenerator.teamNameOf(player, attempt);
            try {
                player.exchangeExpect(SwornProtocol.CMD_CREATE_TEAM,
                        request -> request.putString("teamName", name),
                        SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
                break;
            } catch (VirtualPlayer.BusinessRejectedException e) {
                if (TeamNameGenerator.isNameRejected(e.resultConst())) {
                    continue;   // 这个名字不行：attempt 自增，下一轮换个名字
                }
                throw e;
            }
        }
        // 建队成功只说明"受理了"；队伍对象注册还有一个窗口（见 awaitTeamUsable）。
        awaitTeamUsable(player);
        quitTeam(player);
        awaitTeamGone(player);
    }
}
