package com.zyd.game.gameserver.user;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.Db;
import com.zyd.game.gameserver.db.runtime.DbManager;
import com.zyd.game.gameserver.db.runtime.ResultSetConvertor;

/**
 * <b>渠道 → 账号 的映射读写</b>：分表 {@code Channel2Account<分表号>} 的主键是
 * {@code (ChannelId, ThirdAccount)}。
 *
 * <p><b>分表规则</b>：表名是运行时拼出来的（{@code Channel2Account%s}，后缀取
 * {@code Math.abs(channelId % 100)}）。这类表<b>不在</b>迁移链里，由运行期自动建
 * （见 {@code game-platform/docs/reference/database-schema.md} 的「运行期自动建的分表」一节）——
 * 所以「表不存在」不是配置错误，查空表才是要排查的方向。
 *
 * <p><b>并发</b>：无状态单例，每次调用现取 {@code Db}（走连接池）；没有本地缓存 ——
 * 账号与渠道的绑定会变，缓存反而会读到旧值。
 *
 * <p><b>建号的幂等</b>：{@link #insertChannel2Account} 用 {@code INSERT IGNORE}。
 * 主键冲突表示「别的进程刚刚建过」，调用方必须<b>回读</b>而不是使用自己生成的 accountId
 * —— 否则同一玩家会拿到两个账号。
 */
public class ChannelDAO {

    public static final ChannelDAO instance = new ChannelDAO();

    private static final String SELECT_ACCOUNT_ID_BY_CHANNEL_INFO =
            "SELECT AccountId FROM Channel2Account%s WHERE ChannelId = ? AND ThirdAccount =?";

    private static final String INSERT_CHANNEL2ACCOUNT =
            "INSERT IGNORE INTO Channel2Account%s (ChannelId,ThirdAccount,ThirdUserName,AccountId,ActiveTime)"
                    + " VALUES(?,?,?,?,NOW())";

    private static final int TEST_CHANNEL_ID = 0;

    /** 测试通道的查询（{@code 0_0} 后门用）；等价于 {@link #getAccountId(int, String)} 传 0。 */
    public Long getAccountId4Test(String account) {
        return getAccountId(TEST_CHANNEL_ID, account);
    }

    /**
     * 按渠道身份查 accountId。
     *
     * @return 没有绑定行时为 {@code null}
     */
    public Long getAccountId(int channelId, String thirdAccount) {
        String sql = String.format(SELECT_ACCOUNT_ID_BY_CHANNEL_INFO, Math.abs(channelId % 100));
        Db db = DbManager.getInstance().getDbGroup(DbNames.CHANNEL).getDefaultDb();
        return db.executeQueryObject(sql, new Object[] {channelId, thirdAccount}, ResultSetConvertor.LONG);
    }

    /**
     * 写入渠道绑定（幂等）。
     *
     * @return 影响行数：1 = 本次写入；0 = 已存在（调用方必须回读已有 accountId）
     */
    public int insertChannel2Account(int channelId, String thirdAccount, String thirdUserName, long accountId) {
        String sql = String.format(INSERT_CHANNEL2ACCOUNT, Math.abs(channelId % 100));
        Db db = DbManager.getInstance().getDbGroup(DbNames.CHANNEL).getDefaultDb();
        return db.executeCommand(sql, new Object[] {channelId, thirdAccount, thirdUserName, accountId});
    }
}
