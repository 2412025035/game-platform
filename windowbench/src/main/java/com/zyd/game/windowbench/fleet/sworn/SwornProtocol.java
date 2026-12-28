package com.zyd.game.windowbench.fleet.sworn;

/**
 * <b>结义模块的协议事实</b>：命令号、返回码、报文字段名。
 *
 * <h2>为什么单独一个类</h2>
 * 这些值被四种东西共用：脚本（{@code fleet.script} 里的 {@code SwornReadScript} 等）、
 * 业务原语（{@code fleet.sworn} 里的 {@code SwornTeamOps} / {@code SwornShopOps}）、
 * 替身服务器（测试树）与用例。
 * 混在脚本类里时，"这条命令号是从哪查来的"要翻一个 1200 行的文件才能找到；
 * 单独放一处之后，改协议只需要看这一个文件。
 * <p>
 * <b>全部常量都是 {@code public}</b>：拆包之后使用方分散在 {@code fleet.sworn} /
 * {@code fleet.script} / {@code fleet.cmd} 与测试树里，包级私有在任何一个跨包使用点上都编译不过。
 * 这不是"顺手放宽可见性"，而是承认它本来就是这个工程里的<b>公开协议事实表</b> ——
 * 把它藏起来只会逼使用方各自抄一份常量，而抄出来的副本会跟着协议一起漂移。
 *
 * <h2>取值出处（都不是猜的）</h2>
 * 命令号来自 {@code proto_mapping.xml}，字段名与返回码来自
 * {@code sworn_friendship_message.proto} 与服务端
 * {@code SwornResultConst}。每一条的注释里写了它在服务端对应的处理器与守卫链 ——
 * 那才是"压测端为什么必须这么写"的依据。
 *
 * <h2>并发约定</h2>
 * 纯常量（{@code static final}），无状态、无初始化顺序依赖。
 */
public final class SwornProtocol {

    /**
     * 结义信息：读型、几乎无参数、返回小。进游戏就会拉一次，是最热的读。
     */
    public static final String CMD_INFO = "80_0";
    /**
     * 创建结义小队：<b>写型</b>，且是读路径的状态前提（没队就没得读）。
     * <p>
     * 服务端 {@code SwornHandler.createSwornInfo()}：校验业务开放 → 队名长度/屏蔽词 →
     * 未在队伍中 → 创建条件（{@code common_conf/sworn_friend/sworn.xml} 的"小队创建条件"，
     * 当前是 {@code VipLevelLimit(5)}）→ 扣除创建消耗（当前 {@code 1101003:0}，即不消耗）→
     * <b>经 RMI 异步</b>交给结义服建队。
     * <p>
     * 注意响应里<b>没有队号</b>（只有 {@code resultConst} + {@code changeSetId}）——
     * 队号要从 {@link #CMD_INFO} 的 {@code swornTeamId} 读，见 {@link SwornTeamOps#createTeam}。
     */
    public static final String CMD_CREATE_TEAM = "80_2";
    /**
     * 分片获取小队信息：读型、<b>返回列表</b>，是结义模块里最重的读。
     */
    public static final String CMD_TEAM_SHARDING = "80_4";
    /**
     * 获取可邀请成员：读型、带查询条件。
     * <p>
     * <b>成功路径不写 {@code resultConst}</b>（只写 {@code recommendList}），失败路径才写 ——
     * 所以校验它必须用 {@code exchangeExpectIfPresent}，见 {@link SwornReadPath}。
     */
    public static final String CMD_RECOMMEND = "80_16";
    /**
     * 退出/解散结义小队：<b>写型</b>，服务端 {@code SwornExtension.QUIT_SWORN_TEAM}。
     * <p>
     * 这是打到 {@code sworn_team} 模块的<b>唯一</b>客户端可达入口：
     * {@code SwornHandler.quitSwornTeam} → {@code SwornTeamActorModule.planQuit(...)}
     * → 队伍 actor（{@code SwornTeamActor.planQuit}）。
     * <p>
     * 为什么它可以循环发：该方法<b>没有每日次数限制、也没有消耗</b>
     * （对比建队要校验 VIP/等级与创建条件），所以"建队 → 退队"是唯一能持续给
     * {@code sworn_team} / {@code sworn_global} 制造流量的写型稳态。
     */
    public static final String CMD_QUIT_TEAM = "80_7";
    /**
     * 申请加入小队：{@code SwornHandler.requestJoinSwornTeam}，请求字段 {@code requestTeamId}（int64）。
     * <p>
     * <b>这是压测端唯一可控的"加入"路径</b>：它只需要知道目标<b>队号</b>，
     * 而队号是队长自己能从 {@link #CMD_INFO}（{@code GetSwornResp.swornTeamId}）读出来的。
     * 对比另一条"邀请"路径（{@link #CMD_RECOMMEND 80_16} → 80_14 → 80_9）：
     * 那条要求队长知道<b>队员的 userId</b>，而 {@code 80_16} 的推荐列表由服务端规则给出，
     * 压测端指定不了具体是谁 —— 所以它没法用来编排"指定的 A 和 B"。
     * <p>
     * 服务端守卫链（都会拒绝，读报告时要能对上）：
     * {@code 176012} 业务未开放（<b>队员也必须满足结义门槛</b>）、
     * {@code 176004} 自己已有 2 人队（只有 1 人队放行）、
     * {@code 176013} 目标队不存在、{@code 176014} 目标队已满员、
     * {@code 176016} 已申请过、{@code 176003} 战区不一致、{@code 176018/176020} 互相拉黑。
     */
    public static final String CMD_REQUEST_JOIN = "80_15";
    /**
     * 获取加入小队的申请列表：{@code SwornHandler.getTheJoinSwornTeamRequests}，无请求字段。
     * <p>
     * <b>只有队长能拉</b>（服务端查 {@code teamMasterId}，否则回 {@link #NOT_TEAM_MASTER}）。
     * <p>
     * 一个必须知道的形状：<b>{@code requestRecordList} 是 repeated 字段，不能用
     * {@code hasValue} 判"在不在"</b> —— protobuf 的 {@code hasField} 只对 singular 字段合法，
     * 对它调用会直接抛 {@code IllegalArgumentException: hasField() can only be called on
     * non-repeated fields.}（实测踩到，见 {@link SwornTeamOps#acceptJoinRequest}）。
     * "没人申请"的正确读法是 {@code getList(...).isEmpty()}。
     * <p>
     * 注意这与 {@link #CMD_RECOMMEND} 那处不冲突：{@code exchangeExpectIfPresent} 判的是
     * {@code resultConst}，那是 <b>singular</b> 字段，{@code hasValue} 合法。
     */
    public static final String CMD_JOIN_REQUESTS = "80_13";
    /**
     * 同意加入小队的申请：{@code SwornHandler.acceptTheJoinSwornTeamRequest}，
     * 请求字段 {@code requestUserId}（int64，从 {@link #CMD_JOIN_REQUESTS} 的列表里取）。
     * <p>
     * 两条必须知道的：
     * <ul>
     *   <li>{@link #PLEASE_TRY_LATE} 是<b>可重试</b>的：它表示跨服远端对象那一刻拿不到，
     *       等一下就好（与"业务被拒"不同）；</li>
     *   <li>成功路径是<b>异步</b>的（{@code processUserAcceptRequestAsync}），
     *       响应只代表受理 —— "队员真的进队了"要另外等落地。</li>
     * </ul>
     */
    public static final String CMD_ACCEPT_JOIN = "80_8";

    /**
     * 成功返回码。结义模块的几个响应都用 {@code resultConst}，1 表示成功。
     */
    public static final int RESULT_OK = 1;
    /** 返回码字段名。 */
    public static final String FIELD_RESULT = "resultConst";

    /**
     * {@code SwornResultConst.USER_NOT_IN_TEAM}：玩家还没加入任何结义小队。
     * <p>
     * 单独认这个码，是因为建队是异步的：刚发完 {@link #CMD_CREATE_TEAM} 时小队可能还没挂到
     * 玩家身上，这时 {@link #CMD_INFO} 仍会回它。只有这个码值得等，
     * 别的码（未开放、条件不满足、重名）重试无意义。
     */
    public static final int USER_NOT_IN_TEAM = 176005;

    /**
     * {@code SwornResultConst.SWORN_TEAM_NOT_EXISTS}：玩家数据里的 {@code swornTeamId} 指向一个
     * 在 {@code SwornTeamInfos} 里找不到的小队。
     * <p>
     * 它有两个来源，都值得等而不是当失败：
     * <ul>
     *   <li><b>建队刚受理</b>：跨服回调已经把 {@code swornTeamId} 写到玩家身上，
     *       但队伍对象还没注册到本地的 {@code SwornTeamInfos}；</li>
     *   <li><b>退队刚生效</b>：队伍对象已经移除，但 {@code swornTeamId} 还没被回调归零。</li>
     * </ul>
     * 服务端在 2026-09-22 之前对这两个窗口都是直接解引用 → NPE → 客户端等满 10 秒超时；
     * 修成回本码之后（见模块 {@code copilot-instructions.md} 六·一·四），压测端必须能识别它，
     * 否则会把"正在生效"误判成"服务端出错"而立刻掉队 —— 实测 10 玩家一轮因此掉 4 个。
     * <p>
     * 与 {@link #USER_NOT_IN_TEAM} 的区别：那个是"玩家数据里压根没有队"，
     * 这个是"有队号但队不存在"。压测端在<b>等</b>的时候两者都等，
     * 但 {@link SwornTeamOps#awaitTeamGone} 只认前者 —— 只有 {@code swornTeamId} 真的归零，
     * 下一次建队才不会拿到 {@link #ALREADY_IN_TEAM}。
     */
    public static final int TEAM_NOT_EXISTS = 176013;

    /**
     * {@code SwornResultConst.BUSINESS_NOT_OPEN}：结义业务的前置条件还没满足。
     * <p>
     * 它有两种来源，必须区分对待：
     * <ul>
     *   <li>后门（{@code 999_0} / {@code 999_4}）的效果<b>还没被业务开放判定看到</b> ——
     *       等一会儿就好，这是并发下的常态（实测 30 玩家时每次 2~4 个）；</li>
     *   <li>这个服<b>确实没开放</b>结义 —— 等多久都一样。</li>
     * </ul>
     * 压测端无法从返回码本身区分这两者，所以用<b>有界等待</b>：等够次数还是这个码，
     * 就照实抛出去（报告仍会判成前提类退化），只是慢了 {@code 15 × 200ms = 3s}。
     */
    public static final int BUSINESS_NOT_OPEN = 176012;

    /**
     * {@code SwornResultConst.PLEASE_TRY_LATE}：跨服远端对象那一刻拿不到。
     * <p>
     * 与"业务被拒"的区别在于它是<b>可重试</b>的：服务端代码在
     * {@code SwornGlobalRMIClientGroup.instance.getRemoteObject() == null} 时直接回它，
     * 那一刻过了就好。压测端把它当"最终失败"会让偶发的远端抖动变成掉队
     * （而掉队会把整档判成前提类退化）。
     */
    public static final int PLEASE_TRY_LATE = 176001;

    /**
     * {@code SwornResultConst.USER_NOT_TEAM_MASTER}：这个玩家不是队长。
     * <p>
     * 压测端在"队长侧拉申请列表"时会遇到它 —— 那说明<b>角色分错了</b>
     * （例如序号推出来的 leader 与实际建队的人不一致），是编排问题，不是服务端问题。
     */
    public static final int NOT_TEAM_MASTER = 176007;

    /**
     * {@code SwornResultConst.USER_ALREADY_IN_TEAM}：玩家已经在一个小队里。
     * <p>
     * <b>它不是"服务端拒绝"，而是"上一轮没退队"</b>：{@code SwornReadScript} /
     * {@code SwornReadyScript} 的稳态是读路径，建队之后<b>从不退队</b>；而账号池是固定号复用 ——
     * 于是同一批号再跑时，建队这一步必然回 176004，玩家在 {@code onLoggedIn} 就掉队。
     * <p>
     * 实测（2026-09-22，500 档）：200 个玩家因此中途退出、整档被判成"前提类退化"，
     * 而报告上只有一句 {@code 业务返回非成功码: cmd=80_2, resultConst=176004} ——
     * 看不出"这是上一次自己留下的"。
     */
    public static final int ALREADY_IN_TEAM = 176004;

    /**
     * {@code TextResultConst.CONTAINS_ILLEGAL_CHAR}：队名命中服务端屏蔽词库。
     * <p>
     * 实测踩过：词库（{@code common_conf/text/forbidden_words.txt}，5.5 万条）里有
     * <b>单字符</b>条目 —— {@code v}、{@code q}、{@code X}、{@code M}、{@code G}、
     * {@code -}、{@code &}、{@code <}、{@code >} 等，所以随机生成的队名只要含这些字符就被判非法。
     * 服务端日志有记：{@code <TextService> forbidden text. text=T1vq0t9b}（命中 {@code v} 与 {@code q}）。
     */
    public static final int TEXT_ILLEGAL = 50005;

    /**
     * {@code ResultConst.UNSUPPORT}：队名没过<b>微信文本检查</b>。
     * <p>
     * 为什么它与 {@link #TEXT_ILLEGAL} 要一起处理：<b>有两条不同的检查会拒同一个队名</b> ——
     * 一条是本服屏蔽词库（50005），另一条是微信文本检查：
     * {@code WechatTextCheckService.validText} 在 {@code suggest != "pass"} 时返回
     * {@code ResultConst.UNSUPPORT}（=113，外部游戏服的编号；本仓库 game-platform 的 mainserver
     * 是另一套编号，见其 mainserver/docs/result-codes.md —— 本类对端是外部游戏服，所以这里保持 113）。
     * <p>
     * 实测（2026-09-22，60 个号一次性养成）：{@code swpool-000045} <b>每次都</b>在
     * {@link #CMD_CREATE_TEAM} 上拿到 113，确定性复现。当时只认 50005，于是它被当成
     * "服务端不支持建队"抛了出去，表现是"这一个号怎么都养不成"，
     * 而真实原因只是<b>这个名字不行</b> —— 换个名字就好。
     */
    public static final int WECHAT_TEXT_REJECTED = 113;

    /** 申请列表的字段名（{@code GetTheJoinSwornTeamRequestsResp.requestRecordList}）。 */
    public static final String FIELD_JOIN_REQUESTS = "requestRecordList";
    /** 一条申请里的申请人字段（int64）。 */
    public static final String FIELD_REQUEST_USER_ID = "requestUserId";

    private SwornProtocol() {
    }
}
