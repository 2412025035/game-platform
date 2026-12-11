package com.zyd.game.gameserver.constant;

public class RedisKeys {

    public static class CacheNode extends Node {
        /** 战斗状态 */
        public static final String BATTLE_STATE = "bs";

        public static final String MAIN_FB_PROGRESS = "mbp";
        /**
         * 战斗分享状态
         */
        public static final String BATTLE_SHARE_STATE = "bss";
    }

    public static class BattleNode extends Node {
        /** 战斗录像 */
        public static final String BATTLE_REPLAY_INFO = "bri";
    }

    public static class RankNode extends Node {
        /** 活动排行榜 **/
        public static final String ACTIVITY = "ac_%s_%s_%s";
    }

    public static class MapNode extends Node {
        /**
         * 昵称到userId的映射
         */
        public static final String NICKNAME_TO_USERID = "n2uid_%s_%s";
    }

    public static class SessionNode extends Node {
        public static final String SESSION_ID_KEY_PREFIX = "si_%s";
        /**
         * 会话 token 的索引：{@code st_{token}} → {@code userId|accountId|ip|zoneId|createTimeMs}。
         *
         * <p>由登录网关签发（TTL 与会话一致），游戏服登录时按客户端带来的 token 读它。
         * 与 {@link #SESSION_ID_KEY_PREFIX} 配合：{@code st_} 给出 token 属于谁，
         * {@code si_} 给出该用户当前有效的 token，两者一致才算登录成功。
         */
        public static final String SESSION_TOKEN_KEY_PREFIX = "st_%s";
        public static final String SESSION_LOCATION_KEY_PREFIX = "sloc_%s";
        /**
         * 上一次登录位置。与 {@link #SESSION_LOCATION_KEY_PREFIX} 一起在登录时写入（值相同），
         * 登录失败/换机判定会读它。值必须与既有实现逐字节一致。
         */
        public static final String SESSION_PRE_LOCATION_KEY_PREFIX = "sploc_%s";
        public static final String USER_RECHARGEINFO = "userRecharge_%s";
    }


    public static class CounterNode extends Node {
        public static final String KEY_HOT_RANK_ONLINE = "hot_rank_online";
        public static final String KEY_HOT_RANK_DAILY_FLAG = "hot_rank_daily_online";
    }

    private static class Node {
        public static String buildKey(String format, Object... args) {
            return String.format(format, args);
        }
    }

    public static String buildKey(String format, Object... args) {
        return String.format(format, args);
    }
}
