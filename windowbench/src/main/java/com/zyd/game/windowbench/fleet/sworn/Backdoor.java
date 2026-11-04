package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.fleet.VirtualPlayer;

/**
 * 服务端<b>后门命令</b>（{@code TestExtension} 的 {@code 999_x}）的压测端封装。
 *
 * <h2>为什么压测端需要它</h2>
 * 业务玩法大多带前置门槛（等级、主线进度、VIP…）。用 1 级新号去压，第一条请求就被业务拒绝
 * （例如结义回 {@code 176012 BUSINESS_NOT_OPEN}），测出来的是"前提不成立"而不是承载量。
 * 有两条路可选：
 * <ol>
 *   <li><b>临时放宽服务端配置</b>（改 {@code business.xml} / {@code sworn.xml}）——
 *       能跑通，但动的是<b>共享玩法配置</b>，影响任何用到它的环境，而且必须重启、必须还原
 *       （流程见模块 {@code copilot-instructions.md} §六）；</li>
 *   <li><b>用后门把账号"养成"到满足门槛</b>（本类）—— 只改<b>玩家数据</b>，
 *       不碰任何共享配置，不需要重启，测完也不用还原。</li>
 * </ol>
 * 第二条明显更安全，所以能走第二条就不要走第一条。
 *
 * <h2>前置条件</h2>
 * 服务端必须开后台门：{@code msWorkspaceConfig.xml} 的 {@code <EnableBackdoor>true</EnableBackdoor>}
 * （{@code TestConst.ENABLE_BACK_DOOR}）。没开时后门命令回
 * {@code ILLEGAL_CMD}，本类会把它当成失败抛出去 —— 报错信息里会提示去查这个开关。
 *
 * <h2>用到的两条命令</h2>
 * <ul>
 *   <li>{@link #CMD_THING_ADD} = {@code 999_0}（加事物）：给特殊道具
 *       {@link #SPECIAL_THING_MAJESTY_EXP}（主公经验）一个值，服务端走
 *       {@code SpecialThingSingleOperator_GainMajestyExp} → {@code MajestyService.gainMajestyExp}
 *       → 主公等级按经验表自动提升。<b>这里的"数量"是经验值本身</b>，不是道具个数
 *       （见 {@code ThingParam#getValueAsLong()}）；</li>
 *   <li>{@link #CMD_MAIN_FB_CHANGE_PROGRESS} = {@code 999_4}（主线副本）：
 *       直接把主线进度设到某个关卡 id（服务端会清掉旧进度并重建到该关）。</li>
 * </ul>
 *
 * <h2>门槛怎么查（别按 define id 猜数值）</h2>
 * 这是踩过的坑：{@code business.xml} 里 {@code <Business id="183" levelOpenId="56"
 * chapterOpenId="61"/>} 中的 {@code 56} / {@code 61} 是 <b>define 的 id</b>，不是等级/关卡值。
 * 真实条件要去同一份文件里查那两个 define：
 * <pre>
 *   &lt;LevelOpen id="56" majestyLevel="12"/&gt;        → 主公等级 ≥ 12
 *   &lt;ChapterOpen id="61" mainFbProgress="1#3"/&gt;    → 主线通过第 1 章第 3 关
 * </pre>
 * 一度把 56 当成"等级要 56"写进了留底记录，所以这里明确写出来。
 */
public final class Backdoor {

    /** 加事物（{@code TestExtension.CMD_THING_ADD}）。 */
    public static final String CMD_THING_ADD = "999_0";

    /** 主线副本进度（{@code TestExtension.CMD_MAIN_FB_CHANGE_PROGRESS}）。 */
    public static final String CMD_MAIN_FB_CHANGE_PROGRESS = "999_4";

    /**
     * 主公经验（特殊道具）：取自 {@code common_conf/material/specialThing.xml} 里
     * {@code operator="gainMajestyExp()"} 的那一条。
     * <p>
     * <b>别用代码里的 {@code SpecialConst.MAJESTY_EXP = 9910001}</b> —— 实测那是错的：
     * 服务端回 {@code 299 SPECIAL_THING_DEFINE_NOT_EXIST}。它只被同文件里同样没人用的
     * {@code THING_MAJESTY_EXP} 引用，属于失效的死常量；配置里的真实 id 是 {@code 9900001}
     * （同 id 在 {@code ExportMajestyCompMailLogToExcelJob}、{@code RobotCommand_GPAddThings}
     * 等多处按 {@code THING_MAIN_EXP} 使用）。
     * <p>
     * {@code 9900001 / 100000 = 99} 正好是 {@code ThingType.SPECIAL_THING}，
     * 所以它同时也是合法的 thing id（服务端用这个规则反查类型）。
     * 有 {@code BackdoorConfigConsistencyTest} 读配置守住这个值。
     */
    public static final int SPECIAL_THING_MAJESTY_EXP = 9900001;

    /** 返回码字段名与成功值（{@code ResultConst.SUCCESS = 1}）。 */
    private static final String FIELD_RESULT = "resultConst";
    private static final int RESULT_OK = 1;

    /**
     * 一次给的主公经验，<b>照抄项目自己的机器人命令</b>
     * （{@code 旧版压测工程} 的 {@code RobotCommand_PrepareMajestyLevel}：
     * {@code params = "9900001:294571350"}）。
     * <p>
     * 为什么不自己算：经验表在服务端配置里，压测端复刻它等于多维护一份会漂移的数据。
     * 项目里已有"准备主公等级"的既有做法，直接沿用最省事也最不容易错
     * （多给的部分在满级后被丢弃，没有副作用）。
     */
    public static final long MAJESTY_EXP_FULL_LEVEL = 294_571_350L;

    /**
     * 结义（business 183）要求的主线关卡：{@code ChapterOpen id="61" mainFbProgress="1#3"}。
     */
    public static final int SWORN_REQUIRED_GATE_ID = gateIdOf(1, 3);

    /**
     * VIP 积分（{@code CurrencyConst.VIP_SCORE_ID = 1101014}）：它是<b>基础货币</b>
     * （{@code 1101014 / 100000 = 11 = ThingType.CURRENCY}），所以同样用 {@code 999_0} 加。
     * <p>
     * 为什么必须加它：VIP 等级 = {@code VipConfig.calcVipLevel(VIP 积分)}，
     * 而结义<b>建队</b>带 {@code VipLevelLimit(5)} 门槛（{@code sworn.xml} 的"小队创建条件"）——
     * 只升级/推主线不够，实测卡在 {@code 176017 NOT_SATISFY_CREATE_SWORN_TEAM_CONDITION}。
     * 加 VIP 积分是唯一<b>同步</b>的办法：{@code 999_24}（测试充值）也能提 VIP，
     * 但它不发响应（{@code TestHandler.testRecharge} 只 post 事件、不 sendXtResponse），
     * 压测端等不到应答。
     */
    public static final int CURRENCY_VIP_SCORE = 1101014;

    /**
     * 结义建队要求的 VIP 等级（{@code sworn.xml} 的 {@code VipLevelLimit(5)}）。
     */
    public static final int SWORN_REQUIRED_VIP_LEVEL = 5;

    /**
     * VIP 5 所需的积分：取自 {@code common_conf/vip/vip.xml} 的"累积充值"表
     * （{@code 0|||100|||1100|||3100|||6100|||11100|||…}，第 5 项 = 11100）。
     * <p>
     * 注意别照抄项目里 {@code RobotCommand_GPAddThings} 的 {@code 1101014:8000} ——
     * 8000 按这张表只到 VIP 4（{@code calcVipLevel} 在 {@code vipScore < values[i]} 时返回 {@code i-1}），
     * 那个命令是给"礼包"用的，不是为建队准备的。
     */
    public static final int VIP_SCORE_FOR_LEVEL_5 = 11_100;

    /**
     * 实际给的 VIP 积分：留足余量，避免刚好卡在门槛边界上。
     */
    public static final int VIP_SCORE_PREPARE = 200_000;

    /**
     * 实际跳的主线关卡，<b>照抄项目自己的机器人命令</b>
     * （{@code RobotCommand_PrepareMainFb}：{@code targetGateId = 101001}）。
     * <p>
     * 为什么不用刚好够的 {@link #SWORN_REQUIRED_GATE_ID}（100103）：服务端
     * {@code changeMainFbProgress} 会清掉旧进度、只重建目标章的数据，
     * 跳到一个更靠后的章更稳妥（一次满足更多章节类条件），而且这个值是项目里跑通过的。
     * 两条数值都留在这里，便于以后要"只满足结义"时换成 100103。
     */
    public static final int SWORN_PREPARE_GATE_ID = 101001;

    /**
     * 结义（business 183）要求的主公等级：
     * {@code LevelOpen id="56" majestyLevel="12"} —— 注意 {@code 56} 是 define 的 id，不是等级值。
     */
    public static final int SWORN_REQUIRED_MAJESTY_LEVEL = 12;

    private Backdoor() {
    }

    /**
     * 关卡标题 → 关卡 id：{@code (chapter, order) → 100000 + chapter × 100 + order}。
     * <p>
     * 与 {@code MainFbUtils.gateTitleToId(gateTitle, separator)} 是同一套编码
     * （那份实现在服务端 {@code 业务服工程}，压测端不依赖它，所以这里复刻并加用例守住）。
     * 例：{@code 1#3 → 100103}。
     *
     * @param chapterId 章号（1 起）
     * @param orderNum  关号（1 起）
     */
    public static int gateIdOf(int chapterId, int orderNum) {
        if (chapterId <= 0 || chapterId >= 1000) {
            throw new IllegalArgumentException("章号超出范围（1..999）: " + chapterId);
        }
        if (orderNum <= 0 || orderNum >= 100) {
            throw new IllegalArgumentException("关号超出范围（1..99）: " + orderNum);
        }
        return 100_000 + chapterId * 100 + orderNum;
    }

    /**
     * 把主公等级拉到满级（用于满足"等级 ≥ N"这类门槛）。
     *
     * @throws VirtualPlayer.BusinessRejectedException 后门被拒（多半是 {@code EnableBackdoor} 没开）
     */
    public static void grantMajestyExp(VirtualPlayer player) throws Exception {
        grantMajestyExp(player, MAJESTY_EXP_FULL_LEVEL);
    }

    /**
     * 加指定数量的主公经验。
     *
     * @param exp 经验值（不是道具个数）
     */
    public static void grantMajestyExp(VirtualPlayer player, long exp) throws Exception {
        player.exchangeSetupExpect(CMD_THING_ADD, request -> {
            // 格式 id:value —— SpecialThing.toThingString() 就是 "id:value"。
            request.putString("params", SPECIAL_THING_MAJESTY_EXP + ":" + exp);
        }, FIELD_RESULT, RESULT_OK);
    }

    /**
     * 加指定数量的 VIP 积分（用于满足 {@code VipLevelLimit(N)} 这类门槛）。
     */
    public static void grantVipScore(VirtualPlayer player, int vipScore) throws Exception {
        player.exchangeSetupExpect(CMD_THING_ADD, request -> {
            // 基础货币走 MaterialThing，格式同样是 id:value（多件用 # 连接）。
            request.putString("params", CURRENCY_VIP_SCORE + ":" + vipScore);
        }, FIELD_RESULT, RESULT_OK);
    }

    /**
     * 把"结义可用的三样前置"一次性加好：VIP 积分 + 主公经验。
     * <p>
     * <b>一次请求加两件</b>（{@code #} 分隔）而不是发两次：项目自己的
     * {@code RobotCommand_GPAddThings} 就是这么写的（{@code "1101014:8000#9900001:50000"}），
     * 而且前置准备越少次往返越好 —— 每个玩家都要做一遍，10 个玩家就是 10 倍的次数。
     */
    public static void grantSwornPrepThings(VirtualPlayer player) throws Exception {
        String params = CURRENCY_VIP_SCORE + ":" + VIP_SCORE_PREPARE
                + "#" + SPECIAL_THING_MAJESTY_EXP + ":" + MAJESTY_EXP_FULL_LEVEL;
        player.exchangeSetupExpect(CMD_THING_ADD,
                request -> request.putString("params", params), FIELD_RESULT, RESULT_OK);
    }

    /**
     * 把主线进度设到指定关卡（用于满足"主线通过 X"这类门槛）。
     *
     * @param gateId 关卡 id（用 {@link #gateIdOf(int, int)} 换算）
     */
    public static void advanceMainFb(VirtualPlayer player, int gateId) throws Exception {
        player.exchangeSetupExpect(CMD_MAIN_FB_CHANGE_PROGRESS,
                request -> request.putInt("targetGateId", gateId),
                FIELD_RESULT, RESULT_OK);
    }

    /**
     * 把玩家养成到"结义（business 183）可用"，需要满足三样：
     * <ol>
     *   <li><b>业务开放</b>：主公等级 ≥ {@link #SWORN_REQUIRED_MAJESTY_LEVEL} + 主线通过 1#3
     *       （{@code business.xml} 的 183 条件）—— 否则每条命令回 {@code 176012}；</li>
     *   <li><b>能建队</b>：VIP ≥ {@link #SWORN_REQUIRED_VIP_LEVEL}
     *       （{@code sworn.xml} 的"小队创建条件"）—— 否则 {@code 80_2} 回 {@code 176017}；</li>
     *   <li>建队成功后才能走读路径（三条读命令都要求"已在小队"，否则 {@code 176005}）。</li>
     * </ol>
     * 三样都是<b>改玩家数据</b>，所以整条路径不需要动任何共享玩法配置。
     * <p>
     * 顺序先"加积分/经验"再"推主线"：都只是改数据，但先升级更符合玩家正常过程
     * （万一以后服务端给推图加了等级前置，这个顺序才不会踩到）。
     */
    public static void prepareSworn(VirtualPlayer player) throws Exception {
        grantSwornPrepThings(player);
        advanceMainFb(player, SWORN_PREPARE_GATE_ID);
    }
}
