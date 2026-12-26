package com.zyd.game.gameserver.peer;

import com.zyd.game.gameserver.db.shard.ZoneUserShardRouter;
import com.zyd.game.gameserver.user.item.ItemShardTestSupport;
import com.zyd.game.gameserver.user.mail.ShardedMailboxStore;
import com.zyd.game.gameserver.zone.config.UserDbRouteTable;
import com.zyd.game.gameserver.zone.config.ZoneUserIdCodec;
import com.zyd.game.jdbc.DriverManagerDataSource;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.mail.Mail;
import com.zyd.game.misc.mail.MailIds;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.usermail.MailSendCalls;
import com.zyd.game.rpc.usermail.MailSendCodec;
import com.zyd.game.rpc.usermail.MailSendReply;
import com.zyd.game.rpc.usermail.MailSendRequest;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/**
 * <b>GM 直发邮件的多节点转发 + 真实 MySQL 分片端到端</b>。
 *
 * <p>两个真实 gRPC 入站节点 + 一个真实玩家分片库：
 * <ul>
 *   <li><b>入口节点 A</b>：GM 唯一配置的 `gm.item.peer` 入口，本机没有收件人区号的资产库路由
 *       （{@code localOwner=false}），只负责按拓扑转发；若它尝试本地投递（{@code MAIL_DISABLED}）
 *       测试会失败 —— 所以成功落库一定经过了转发；</li>
 *   <li><b>归属节点 B</b>：用生产 {@link ShardedMailboxStore} + {@link ZoneUserShardRouter} 把邮件写进
 *       真实 {@code user_mail}（含持久发号 {@code user_mail_seq} 与 {@code ClaimCommandId}）；</li>
 *   <li><b>GM 侧</b>：逐字节走 {@code user.mail.send} 线格式 + token 上下文。</li>
 * </ul>
 *
 * <p>断言四件事：①转发后行落在真实分片，字段与幂等键完整；②同键同载荷重试
 * {@code DUPLICATE} 不新增行；③同键异载荷 {@code SOURCE_CONFLICT}；④入口口令错误在业务前被拒；
 * ⑤落库的邮件仍可按普通路径领取（库内标已领）。
 *
 * <p><b>缺省跳过</b>：没给 {@code -Dplatform.db.properties} 时不跑。
 */
public class ForwardedMailRealDbTest {

    private static final String FIXTURE_DATABASE = "platform_test_mail_forward";
    private static final int ZONE_B = 18;
    private static final long USER_B = ZoneUserIdCodec.encode(ZONE_B, 1);
    private static final long DAY = 86_400_000L;
    private static final long DEADLINE_MS = 5_000L;
    private static final String TOKEN = "secret";
    private static final String REQUEST_KEY = "fwd-20261226";
    private static final String OPERATOR = "alice";
    private static final String TITLE = "转发补偿";
    private static final String BODY = "多节点转发真实库";
    private static final String ATTACHMENTS = "currency:11:6";

    private Jdbc jdbc;
    private RpcServer serverA;
    private RpcServer serverB;
    private EntryNodeAndOwner nodes;

    private static MailSendRequest request(String requestKey, String title, long expireAtMs) {
        return new MailSendRequest(requestKey, USER_B, OPERATOR, "COMPENSATION", "COMPENSATION",
                title, BODY, ATTACHMENTS, expireAtMs);
    }

    @Before
    public void setUp() {
        Properties properties = ItemShardTestSupport.loadProperties();
        String url = properties.getProperty("url");
        String user = properties.getProperty("user");
        String password = properties.getProperty("password");
        DataSource admin = new DriverManagerDataSource(url, user, password);
        ItemShardTestSupport.ensureSchema(admin, FIXTURE_DATABASE);
        jdbc = new Jdbc(new DriverManagerDataSource(
                ItemShardTestSupport.withDatabase(url, FIXTURE_DATABASE), user, password));
        clean();

        UserDbRouteTable ownerRoute = UserDbRouteTable.of(
                Map.of(ZONE_B, FIXTURE_DATABASE), Set.of(ZONE_B), Map.of());
        ShardedMailboxStore ownerStore = new ShardedMailboxStore(new ZoneUserShardRouter(
                () -> ownerRoute,
                alias -> FIXTURE_DATABASE.equals(alias) ? jdbc : null,
                "user_mail"));
        Map<String, PeerCallHandler> ownerHandlers = PeerMailSendOperation.bind(
                () -> Optional.of(ownerStore::deliverIfAbsent), TOKEN, null);
        serverB = RpcServer.start(0, new PeerCallServer(ownerHandlers).bind());

        PeerMailSendForwarder forwarder = new PeerMailSendForwarder(
                userId -> false,
                userId -> List.of("127.0.0.1:" + serverB.port()),
                PeerMailSendForwarder.grpcSender(new UserCallConfig(List.of(), DEADLINE_MS, TOKEN)));
        AtomicInteger localDeliveries = new AtomicInteger();
        Map<String, PeerCallHandler> entryHandlers = PeerMailSendOperation.bind(
                () -> Optional.of((commandId, draft) -> {
                    // 入口节点本来就不该本地投递：能看到这个计数说明转发没生效。
                    localDeliveries.incrementAndGet();
                    return Optional.empty();
                }), TOKEN, forwarder);
        serverA = RpcServer.start(0, new PeerCallServer(entryHandlers).bind());
        nodes = new EntryNodeAndOwner(serverA.port(), localDeliveries);
    }

    @After
    public void tearDown() {
        if (serverA != null) {
            serverA.close();
        }
        if (serverB != null) {
            serverB.close();
        }
        if (jdbc != null) {
            clean();
        }
    }

    @Test
    public void forwardedMailLandsInOwnerShardAndRetriesAreIdempotent() throws Exception {
        // 重试必须原样带回同一份请求（含绝对 expireAtMs）：GM 的 requestKey 幂等按整份载荷判同。
        long expireAtMs = System.currentTimeMillis() + DAY;
        MailSendRequest firstRequest = request(REQUEST_KEY, TITLE, expireAtMs);
        MailSendReply first = sendToEntry(firstRequest);
        assertTrue("首次直发应投递成功：" + first, first.delivered());
        assertEquals("OK", first.reason());
        assertEquals("mailId 来自归属分片的持久发号", 1L, first.mailId());
        assertEquals("入口节点不应本地投递", 0, nodes.localDeliveries().get());

        String sourceCommandId = "gm:" + REQUEST_KEY + ":" + USER_B;
        String claimCommandId = MailIds.claimCommandId(USER_B, 1L);
        assertEquals(1, count(
                "SELECT COUNT(*) FROM user_mail WHERE UserId=? AND MailId=? AND SourceCommandId=?"
                        + " AND ClaimCommandId=? AND Operator=? AND Reason=? AND Title=? AND Body=?"
                        + " AND Attachments=? AND ClaimedAtMs IS NULL AND WithdrawnAtMs IS NULL",
                USER_B, 1L, sourceCommandId, claimCommandId, OPERATOR, "COMPENSATION",
                TITLE, BODY, ATTACHMENTS));
        assertEquals("持久序号已推进", 2L,
                jdbc.queryLong("SELECT NextMailId FROM user_mail_seq WHERE UserId=?", USER_B)
                        .orElseThrow());

        MailSendReply retry = sendToEntry(firstRequest);
        assertFalse("同键同载荷重试不是新投递", retry.delivered());
        assertEquals("DUPLICATE", retry.reason());
        assertEquals("重试不新增行", 1, count("SELECT COUNT(*) FROM user_mail WHERE UserId=?", USER_B));

        MailSendReply conflict = sendToEntry(request(REQUEST_KEY, "同键不同载荷", expireAtMs));
        assertFalse(conflict.delivered());
        assertEquals("SOURCE_CONFLICT", conflict.reason());
        MailSendReply expiredConflict = sendToEntry(request(REQUEST_KEY, TITLE, expireAtMs + 1));
        assertFalse(expiredConflict.delivered());
        assertEquals("显式过期时刻参与同键载荷比较", "SOURCE_CONFLICT", expiredConflict.reason());
        assertEquals("冲突不改原邮件", 1, count(
                "SELECT COUNT(*) FROM user_mail WHERE UserId=? AND Title=?", USER_B, TITLE));

        // 转发落库的邮件是正常的待领邮件：按普通路径能标记已领，再领不可领。
        ShardedMailboxStore reader = new ShardedMailboxStore(new ZoneUserShardRouter(
                () -> UserDbRouteTable.of(Map.of(ZONE_B, FIXTURE_DATABASE), Set.of(ZONE_B), Map.of()),
                alias -> FIXTURE_DATABASE.equals(alias) ? jdbc : null,
                "user_mail"));
        Mail mail = reader.find(USER_B, 1L).orElseThrow();
        long claimAt = System.currentTimeMillis() + 1_000L;
        assertTrue("落库邮件此时应可领取", mail.claimableAt(claimAt));
        assertNull(mail.claimedAtMs());
        assertTrue(reader.claim(mail, claimAt));
        Mail claimed = reader.find(USER_B, 1L).orElseThrow();
        assertNotNull(claimed.claimedAtMs());
        assertFalse("已领后不可再领", claimed.claimableAt(claimAt + 1_000L));
    }

    @Test
    public void wrongTokenIsRejectedBeforeForwarding() throws Exception {
        MailSendRequest request = request(REQUEST_KEY, TITLE, System.currentTimeMillis() + DAY);
        PeerCallReply reply = call(request, Map.of("token", "wrong-token"), 3_000L);
        assertEquals(PeerStatus.REJECTED, reply.status());
        assertEquals("BAD_TOKEN", reply.reason());
        assertEquals("口令错误时不应写入任何邮件", 0,
                count("SELECT COUNT(*) FROM user_mail WHERE UserId=?", USER_B));
    }

    private MailSendReply sendToEntry(MailSendRequest request) throws Exception {
        PeerCallReply reply = call(request, Map.of("token", TOKEN), DEADLINE_MS);
        assertEquals("入口应返回 OK 传输结论（业务结论在载荷里）：" + reply.message()
                + " reason=" + reply.reason(), PeerStatus.OK, reply.status());
        return (MailSendReply) new MailSendCodec().decodeReply(reply.payload());
    }

    private PeerCallReply call(MailSendRequest request, Map<String, String> context,
                               long deadlineMs) throws Exception {
        byte[] payload = new MailSendCodec().encodeRequest(new Object[]{request});
        try (PeerCallClient client = PeerCallClient.connect("127.0.0.1", nodes.port(), deadlineMs)) {
            return client.call(MailSendCalls.OPERATION, context, payload);
        }
    }

    private int count(String sql, Object... args) {
        return jdbc.query(sql, rs -> rs.getInt(1), args).get(0);
    }

    private void clean() {
        jdbc.update("DELETE FROM user_mail WHERE UserId = ?", USER_B);
        jdbc.update("DELETE FROM user_mail_seq WHERE UserId = ?", USER_B);
    }

    private record EntryNodeAndOwner(int port, AtomicInteger localDeliveries) {
    }
}
