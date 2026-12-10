package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;

/**
 * <b>渠道 → 账号 的映射查询</b>（内部实现，目前只有测试通道在用）：
 * 从分表 {@code Channel2Account<分表号>} 里按 {@code (ChannelId, ThirdAccount)} 查 {@code AccountId}。
 *
 * <p><b>分表规则</b>：表名是运行时拼出来的（{@code Channel2Account%s}，后缀取
 * {@code Math.abs(channelId % 100)}，当前唯一入口用 {@code TEST_CHANNEL_ID = 0} 所以落到
 * {@code Channel2Account0}）。这类表<b>不在</b>迁移链里，由运行期自动建
 * （见 {@code platform/docs/database-schema.md} 的「运行期自动建的分表」一节）——
 * 所以「表不存在」不是配置错误，查空表才是要排查的方向。
 *
 * <p><b>并发</b>：无状态单例，每次调用现取 {@code Db}（走连接池）；没有本地缓存 ——
 * 账号与渠道的绑定会变，缓存反而会读到旧值。
 *
 * <p><b>边界</b>：只做查询，<b>不建号</b>；查不到时返回 {@code null}，
 * 调用方（{@code UserLoginParam4Test}）必须自己处理 null。
 */
public class ChannelDAO {

    public static final ChannelDAO instance = new ChannelDAO();

    private static final String SELECT_ACCOUNT_ID_BY_CHANNEL_INFO = "SELECT AccountId FROM Channel2Account%s WHERE ChannelId = ? AND ThirdAccount =?";

    private static final int TEST_CHANNEL_ID = 0;

    public Long getAccountId4Test(String account) {
        String sql = String.format(SELECT_ACCOUNT_ID_BY_CHANNEL_INFO, Math.abs(TEST_CHANNEL_ID % 100));
        Db db = DbManager.getInstance().getDbGroup(DbNames.CHANNEL).getDefaultDb();
        return db.executeQueryObject(sql, new Object[]{TEST_CHANNEL_ID, account}, ResultSetConvertor.LONG);
    }

}
