package com.zyd.game.misc.match;

import java.util.List;

import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

/**
 * <b>跨服匹配队列的 Redis 装配</b>：从跨服配置导出的系统属性建连接池与 {@link RedisMatchQueueStore}。
 *
 * <h2>键（与 {@code crossserver.properties} 同名）</h2>
 * <pre>
 * matchQueue.redis.host=127.0.0.1
 * matchQueue.redis.port=6379
 * matchQueue.redis.db=0        # 可选，默认 0
 * </pre>
 *
 * <p><b>为什么从系统属性读</b>：玩法模块由 {@code ServiceLoader} 无参实例化，拿不到配置对象；
 * 宿主在装载模块前把配置里的这三项放进系统属性（进程级配置，与 {@code -D} 等价）。
 * 缺 host / port 时返回 {@code null}（模块退化为「入队必拒」），但配置解析阶段对启用了
 * {@code ddz-match} 却缺 Redis 的配置已经直接报错 —— 生产不会静默跑到这里。
 *
 * <p><b>为什么单独一个类</b>：让「配置键名」只有一份出处（跨服配置校验与模块装配都引用它）。
 */
public final class MatchQueueRedis {

    public static final String PROP_HOST = "matchQueue.redis.host";
    public static final String PROP_PORT = "matchQueue.redis.port";
    public static final String PROP_DB = "matchQueue.redis.db";

    /** 连接池节点别名（同一进程只建一份；重复 init 会替换并关闭旧池）。 */
    public static final String NODE_NAME = "crossserver_match";

    private static final int MAX_TOTAL = 8;
    private static final int MAX_IDLE = 8;
    private static final long MAX_WAIT_MS = 2_000L;
    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final int SO_TIMEOUT_MS = 2_000;

    private MatchQueueRedis() {
    }

    /**
     * 按系统属性打开匹配队列；缺 host / port 返回 {@code null}，值非法抛 {@link IllegalStateException}。
     */
    public static MatchQueueStore openIfConfigured() {
        String host = trimToNull(System.getProperty(PROP_HOST));
        String portText = trimToNull(System.getProperty(PROP_PORT));
        if (host == null || portText == null) {
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(portText);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(PROP_PORT + " 不是整数：" + portText, e);
        }
        if (port <= 0 || port > 65535) {
            throw new IllegalStateException(PROP_PORT + " 越界（1..65535）：" + port);
        }
        int db = 0;
        String dbText = trimToNull(System.getProperty(PROP_DB));
        if (dbText != null) {
            try {
                db = Integer.parseInt(dbText);
            } catch (NumberFormatException e) {
                throw new IllegalStateException(PROP_DB + " 不是整数：" + dbText, e);
            }
            if (db < 0) {
                throw new IllegalStateException(PROP_DB + " 不能为负：" + db);
            }
        }
        RedisManager.instance().init(List.of(new RedisNodeSpec(NODE_NAME, host, port, db, MAX_TOTAL, MAX_IDLE,
                MAX_WAIT_MS, false, CONNECT_TIMEOUT_MS, SO_TIMEOUT_MS)));
        RedisNode node = RedisManager.instance().getRedisNode(NODE_NAME);
        return new RedisMatchQueueStore(node);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
