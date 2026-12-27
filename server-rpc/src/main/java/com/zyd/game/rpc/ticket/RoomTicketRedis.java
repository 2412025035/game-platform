package com.zyd.game.rpc.ticket;

import java.util.List;

import com.zyd.game.redis.RedisManager;
import com.zyd.game.redis.RedisNode;
import com.zyd.game.redis.RedisNodeSpec;

/**
 * <b>房间票据的 Redis 装配</b>：从进程配置导出的系统属性建连接池并包装成 {@link RoomTicketStore}。
 *
 * <h2>键（跨服配置与游戏服 {@code -D} 同名）</h2>
 * <pre>
 * ticket.redis.host=127.0.0.1
 * ticket.redis.port=6379
 * ticket.redis.db=0        # 可选，默认 0
 * </pre>
 *
 * <p><b>为什么从系统属性读</b>：跨服的玩法模块由 {@code ServiceLoader} 无参实例化，拿不到配置对象；
 * 宿主在装载模块前把配置里的这三项放进系统属性（进程级配置，与 {@code -D} 等价）。
 * 游戏服（{@code mainserver}）则通过启动参数 {@code -Dticket.redis.host=...} 提供同一组键。
 * 两边必须指向<b>同一个 Redis 库</b>，否则签发的票在跨服侧查不到（现象是全部进房回
 * {@code TICKET_REPLAYED}，看起来像「票据全部被重放」）。
 *
 * <p><b>未配置时返回 {@code null}</b>：跨服仍可服务路径 A（只凭 {@code leaseEpoch} 进房）；
 * 带票请求会明确回 {@code TICKET_UNAVAILABLE}，不会静默放行。游戏服未配置时不签票，
 * 同样不影响路径 A。
 *
 * <p><b>连接池节点名</b>：{@value #NODE_NAME}（进程内唯一）。{@link RedisManager#init} 同名替换、
 * 不同名保留，因此不会影响进程里已有的节点（游戏服的 session / cache 等）。
 */
public final class RoomTicketRedis {

    public static final String PROP_HOST = "ticket.redis.host";
    public static final String PROP_PORT = "ticket.redis.port";
    public static final String PROP_DB = "ticket.redis.db";

    /** 连接池节点别名（进程内只建一份；重复 init 会替换并关闭旧池）。 */
    public static final String NODE_NAME = "room_ticket";

    private static final int MAX_TOTAL = 8;
    private static final int MAX_IDLE = 8;
    private static final long MAX_WAIT_MS = 2_000L;
    private static final int CONNECT_TIMEOUT_MS = 2_000;
    private static final int SO_TIMEOUT_MS = 2_000;

    private RoomTicketRedis() {
    }

    /**
     * 按系统属性打开票据存储；缺 host / port 返回 {@code null}，值非法抛 {@link IllegalStateException}。
     */
    public static RoomTicketStore openIfConfigured() {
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
        return new RoomTicketStore(node);
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
