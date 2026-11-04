package com.zyd.game.windowbench.fleet.sworn;

import com.zyd.game.windowbench.BenchLog;
import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.protobuf.support.ProtobufMessage;
import org.apache.logging.log4j.Logger;

import java.util.List;

/**
 * <b>商店与「好友结义任务」</b>：给 {@code sworn_user} 模块制造流量的那两步。
 *
 * <h2>为什么这两件事放在同一个类里</h2>
 * 它们必须一起看：任务项的<b>进度来源就是商店购买次数</b>
 * （{@code taskPoint(20050022)} ← {@code shopBuyTimes(shopId=1#2)}）。
 * 拆成两个文件的话，改商店配置的人不会想到任务那一步也跟着变，
 * 而失败现象是"任务完成了但 {@code sworn_user} 一点动静都没有"——
 * 那个方向查起来很绕（见 {@link #finishSwornShopBuyTask} 的触发链）。
 *
 * <h2>为什么需要它（{@code SwornWriteScript} 的稳态为什么不够）</h2>
 * {@code SwornWriteScript} 的稳态是"建队 → 退队"，它打到 {@code sworn_team} 与
 * {@code sworn_global}，但<b>一条消息都进不了 {@code sworn_user}</b>：
 * 那个模块只由"完成结义任务"触发，而任务有每日次数限制（每人每天一次）。
 * 所以 {@code sworn_user} 的流量只能来自"每个玩家一次"的这两步 ——
 * 这也决定了它的额度需求天然远低于热点模块。
 *
 * <h2>记账口径</h2>
 * 三步都走 {@code exchangeSetupExpect}（<b>SETUP</b>，不计业务指标）：
 * 它们是"每人一次"的前置数据准备，混进稳态业务延迟会让 p99 被这一次重请求主导。
 * 但失败照样会抛出并记原因 —— 前置没成立时整轮负载就是假的。
 *
 * <h2>并发约定</h2>
 * 无状态静态方法；每个玩家的调用都在它自己的线程上串行发生。
 *
 * <h2>为什么是 {@code public}</h2>
 * 唯一的使用方是 {@code fleet.script.SwornWriteScript}，两者不在同一个包 ——
 * 包级私有在拆包之后编译不过（那正是"归属要想清楚"的信号：这两个动作只属于
 * {@code sworn-write} 这个脚本的前置，不该被别的脚本顺手复用）。
 */
public final class SwornShopOps {

    private static final Logger LOG = BenchLog.of(SwornShopOps.class);

    /**
     * 完成任务：{@code TaskExtension.CMD_FINISH_TASK}，请求字段 {@code type} 与 {@code itemId}。
     */
    static final String CMD_FINISH_TASK = "9_1";
    /**
     * 商店：获取用户商店信息（{@code RefreshableShopExtension.UpCmds.CMD_LOAD_USER_SHOP_INFOS}）。
     */
    static final String CMD_LOAD_SHOP_INFOS = "8_0_0";
    /**
     * 商店：购买商品（{@code RefreshableShopExtension.UpCmds.CMD_BUY_GOODS}）。
     */
    static final String CMD_BUY_GOODS = "8_0_1";

    /**
     * 普通商店的 {@code subShopId}。
     * <p>
     * 取值出处：{@code common_conf/shop/refreshable_shop.xml} 第一行
     * {@code <Shop id="1" shopId="1" name="普通商店" ... condition="majestyLevelLimit(4)" isOnline="1"/>}
     * —— 请求字段用的是 {@code id}（这里等于 1），而 {@code shopId} 是
     * {@code ShopBuyTimeEvent} 带的那个值（也等于 1）。
     * <p>
     * 为什么选它而不是"刷新商店"（{@code id=90, shopId=2}）：后者的门槛是
     * {@code userLevel(61,71)}，而普通商店只要 {@code majestyLevelLimit(4)} ——
     * {@link Backdoor#prepareSworn} 已经把主公等级拉满，所以普通商店必然开门。
     */
    private static final int SUB_SHOP_ID_NORMAL = 1;
    /**
     * 请求商店数据时上报的客户端版本。
     * <p>
     * 故意用一个不可能等于服务端当前版本的值：{@code RefreshableShopHandler.loadUserShopInfos}
     * 只在 {@code curVersion == clientVersion} 时回 {@code getSimpleView}（不含 {@code grids}），
     * 否则回 {@code getDetailView}（含 {@code grids}）—— 而购买需要 {@code gridId}。
     */
    private static final int CLIENT_VERSION_STALE = 0;
    /**
     * {@code ShopResultConst.VERSION_INCONSISTENT}：读到的版本与购买时的不一致（商店自动刷新了）。
     * <p>
     * 单独认它是因为它<b>可重试</b>：重新读一次版本再买即可。
     * 其它商店返回码（门槛不够、次数上限、商品下架）重试多少次都一样。
     */
    private static final int VERSION_INCONSISTENT = 8001;
    /**
     * 商店"读版本 → 购买"的重试次数。
     * <p>
     * 竞态窗口是毫秒级，而普通商店的自动刷新策略是
     * {@code autoRefreshTimePoints="intervalZoneOpen(day=1)"}（每天一次），
     * 所以正常情况不会触发；留 3 次是给"跨过刷新时刻"留退路。
     */
    private static final int BUY_ATTEMPTS = 3;

    /**
     * 结义任务的任务类型。
     * <p>
     * 取值出处：{@code common_conf/sworn_friend/sworn.xml} 的
     * {@code <Data key="积分任务类型" value="46"/>}，由 {@code SwornContext} 读入；
     * 配置表侧对应 {@code common_conf/task/normal_task.xml} 的
     * {@code <TaskType type="46" name="好友结义任务" .../>}。
     * <p>
     * <b>不是猜的</b>：{@code SwornEventHandler.finishTask} 的第一行就是
     * {@code if (event.type != SwornContext.INSTANCE.getScoreSourceTaskType()) return;}，
     * 所以这个数字写错的表现是"任务完成了但 {@code sworn_user} 一点动静都没有"。
     */
    private static final int TASK_TYPE = 46;
    /**
     * 「普通或商店购买 1 次」的任务项 id。
     * <p>
     * 取值出处：{@code normal_task.xml} 的 {@code <TaskItemBatch name="好友结义任务">}
     * 第 3 项 —— {@code <TaskItem id="3" title="普通或商店购买1次"
     * progressSource="taskPoint(20050022)" totalProgress="1" .../>}。
     * <p>
     * 为什么选这一项：{@code totalProgress=1}，只要买一次就满，是 6 个任务项里代价最低的。
     * 其余几项分别要求"日常活跃 100"（{@code taskPoint(20050024)}）、
     * "排行榜点赞 3 次"（{@code RankClickLike(type=0)}，且同一玩家不能重复点赞，
     * 测试服排行榜可能是空的）、"军团同契 5 次"、"友情点赠送 10 次"。
     * <p>
     * {@code nextItemId} 全为空，所以任务项之间<b>没有前置依赖</b>，可以直接完成这一项。
     */
    private static final int TASK_ITEM_SHOP_BUY = 3;

    private SwornShopOps() {
    }

    /**
     * 从普通商店买 1 件商品。
     * <p>
     * 这一步<b>不是</b>为了买东西，而是为了给「好友结义任务」的任务项 3
     * （{@code taskPoint(20050022)}，进度来源 {@code shopBuyTimes(shopId=1#2)}）填进度 ——
     * 没有满进度的任务项，完成任务会被 {@code PROGRESS_NOT_FULL} 挡回去，
     * {@code TaskFinishEvent} 就不会发出，{@code sworn_user} 也就不会被碰到。
     * <p>
     * 触发链（服务端）：{@code RefreshableShopHandler.buyGoods}
     * → {@code EventBus.post(new ShopBuyTimeEvent(user, define.getShopId(), ...))}
     * → {@code ShopBuyTimes}（{@code shopIdSet} 来自配置 {@code shopId=1#2}）判定命中
     * → 任务点 +1。
     */
    public static void buyFromShop(VirtualPlayer player) throws Exception {
        for (int attempt = 1; ; attempt++) {
            ShopGrid grid = loadNormalShopGrid(player);
            try {
                player.exchangeSetupExpect(CMD_BUY_GOODS, request -> {
                    request.putInt("subShopId", SUB_SHOP_ID_NORMAL);
                    request.putInt("gridId", grid.gridId());
                    request.putInt("version", grid.version());
                    request.putInt("num", 1);
                }, SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
                return;
            } catch (VirtualPlayer.BusinessRejectedException e) {
                if (e.resultConst() != VERSION_INCONSISTENT || attempt >= BUY_ATTEMPTS) {
                    throw e;
                }
                LOG.warn("商店版本在读取与购买之间变了（{}），重读一次再买，第 {} 次（account={}）",
                        VERSION_INCONSISTENT, attempt, player.account());
            }
        }
    }

    /**
     * 读一次普通商店，返回第一个可购买的格子。
     * <p>
     * 上报的客户端版本故意用 {@link #CLIENT_VERSION_STALE}：服务端只在
     * {@code curVersion == clientVersion} 时回不含 {@code grids} 的简化视图，
     * 用过期版本才能拿到带 {@code grids} 的详情视图（购买需要 {@code gridId}）。
     */
    private static ShopGrid loadNormalShopGrid(VirtualPlayer player) throws Exception {
        ProtobufMessage response = player.exchangeSetupExpect(CMD_LOAD_SHOP_INFOS, request -> {
            request.putList("subShopIds", List.of(SUB_SHOP_ID_NORMAL));
            request.putList("versions", List.of(CLIENT_VERSION_STALE));
        }, SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
        List<ProtobufMessage> infos = response.getList("infos");
        for (ProtobufMessage info : infos) {
            if (info.getInt("subShopId") != SUB_SHOP_ID_NORMAL) {
                continue;
            }
            for (ProtobufMessage grid : info.<ProtobufMessage>getList("grids")) {
                int gridId = grid.getInt("gridId");
                if (gridId >= 0) {
                    return new ShopGrid(info.getInt("version"), gridId);
                }
            }
        }
        // 不静默跳过：这里失败意味着"这一轮的负载根本没成立"（没买东西 → 任务进度不满 →
        // 完不成任务 → sworn_user 一次都不会被碰到），必须让它带着定位信息抛出来。
        // 账号进日志不进消息，理由同 SwornTeamOps.awaitTeamUsable（去重键必须跨玩家稳定）。
        LOG.warn("普通商店（subShopId={}）没有可购买的格子，account={}",
                SUB_SHOP_ID_NORMAL, player.account());
        throw new IllegalStateException("普通商店（subShopId=" + SUB_SHOP_ID_NORMAL
                + "）没有可购买的格子；常见原因是门槛没到（该商店要求 majestyLevelLimit(4)）"
                + "或商品全部下架");
    }

    /**
     * 完成「好友结义任务」的任务项 3（普通或商店购买 1 次）。
     * <p>
     * 这是打到 {@code sworn_user} 的唯一一步：服务端 {@code TaskHandler.finishTask}
     * → {@code EventBus.post(new TaskFinishEvent(user, 46, 3))}
     * → {@code SwornEventHandler.finishTask}（要求 {@code event.type == 46} 且玩家已在小队里）
     * → {@code SwornUserActorModule.addScore(userId, ...)}。
     * <p>
     * 计数用 SETUP：它同样是"每人一次"的准备工作（任务项 {@code finishTimesLimit="1"}），
     * 把它算进稳态吞吐会把 {@code SwornWriteScript} 的吞吐虚高成"每人一次"的假数字。
     */
    public static void finishSwornShopBuyTask(VirtualPlayer player) throws Exception {
        player.exchangeSetupExpect(CMD_FINISH_TASK, request -> {
            request.putInt("type", TASK_TYPE);
            request.putInt("itemId", TASK_ITEM_SHOP_BUY);
        }, SwornProtocol.FIELD_RESULT, SwornProtocol.RESULT_OK);
    }

    /**
     * 普通商店的一次可购买目标。
     * <p>
     * 为什么把 {@code version} 和 {@code gridId} 绑在一起返回：购买请求必须带上与"读到那一刻"
     * 一致的 {@code version}，否则服务端回 {@code 8001}。两者分别来自同一次读商店响应，
     * 拆成两次调用就会出现"用旧 version 配新 gridId"的错配。
     *
     * @param version 服务端当前版本（原样回传给购买请求）
     * @param gridId  可购买格子的 id（{@code -1} 表示该格子不展示，服务端约定）
     */
    private record ShopGrid(int version, int gridId) {
    }
}
