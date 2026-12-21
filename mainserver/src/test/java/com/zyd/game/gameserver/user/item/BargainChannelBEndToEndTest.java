package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.zyd.game.gameserver.constant.ResultConst;
import com.zyd.game.gameserver.peer.PeerMailDeliverOperation;
import com.zyd.game.gameserver.user.mail.MailboxService;
import com.zyd.game.jdbc.Jdbc;
import com.zyd.game.misc.item.ItemChangeReason;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemResult;
import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.item.SimpleItemCatalog;
import com.zyd.game.misc.mail.JdbcMailboxStore;
import com.zyd.game.misc.mail.MailboxStore;
import com.zyd.game.rpc.core.RpcServer;
import com.zyd.game.rpc.peer.PeerCallClient;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallReply;
import com.zyd.game.rpc.peer.PeerCallServer;
import com.zyd.game.rpc.peer.PeerStatus;
import com.zyd.game.rpc.useritem.ItemGrantCodec;
import com.zyd.game.rpc.useritem.ItemGrantReply;
import com.zyd.game.rpc.useritem.ItemGrantRequest;

/**
 * <b>跨服砍价通道 B 的端到端</b>：跨服宿主 → {@code user.item.grant} 线 → 游戏服发放入站。
 *
 * <h2>它与 {@link PeerItemGrantOperationTest} 的分工</h2>
 * 那边用替身把「判在线 / 转邮件 / 判重 / 降级」四条分支各自钉住；这里把<b>真实的三样东西</b>
 * 拼起来再跑一遍：真实的 gRPC 端口（{@link RpcServer} + {@link PeerCallServer} + 契约登记）、
 * 真实的物品写路径（{@link ItemWriteTestFixture} 的余额快照 / 命令记录 / 流水）、
 * 真实的 {@code user_mail} 表（{@code Uk_User_SourceCmd} 唯一键）。缺这条时，
 * 「线上传输格式 + 入站分支 + 落库顺序」三者任一接错都不会有人发现 —— 单测全绿，线上多发或少发。
 *
 * <h2>为什么调用侧走裸线而不是类型化 Remote</h2>
 * 跨服宿主真正用的是 {@code PeerGameServerGateway.callUserAction}：裸
 * {@link PeerCallClient} + {@code crossserver.*} 上下文 + 契约编解码。这里逐字节照抄那条路，
 * 才能在「网关改了上下文键名 / 忘了带 commandId」时红。
 *
 * <h2>四条断言（对应设计 §7.2 通道 B 的承诺）</h2>
 * <ol>
 *   <li>在线 → 经该用户的<b>串行 lane</b>实时入包，应答 {@code COMMITTED/SUCCESS}；</li>
 *   <li>同 {@code commandId} 重放 → 仍是 {@code COMMITTED}，但物品只加一次；</li>
 *   <li>离线 → 库存<b>一个字节都不写</b>，只写一封 {@code SourceCommandId} 相同的邮件；
 *       重放不多一封；玩家登录后领取能真的拿到物品（闭环）；</li>
 *   <li>离线且邮箱未启用 → {@code REJECTED/MAIL_NOT_AVAILABLE}，库存与邮箱都空（确定没执行）。</li>
 * </ol>
 *
 * <p>缺省跳过：没给 {@code -Dplatform.db.properties} 时不跑（{@link ItemStoreTestDatabase} 自己 Assume）。
 */
public class BargainChannelBEndToEndTest {

    private static final String FIXTURE_DATABASE = "platform_test_bargain";

    private static final long ONLINE_USER = 7101L;
    private static final long OFFLINE_USER = 7102L;
    private static final int DEFINE_ID = 1;
    private static final long AMOUNT = 500L;

    /** 与生产同量级：跨服命令身份形如 {@code cross:<purpose>:<period>:<biz>:<userId>}。 */
    private static final String ONLINE_COMMAND = "cross:bargain:p1:20261211:7101";
    private static final String OFFLINE_COMMAND = "cross:bargain:p1:20261211:7102";

    private static final long DEADLINE_MS = 5_000L;
    private static final long GATE_WAIT_MS = 3_000L;

    private static final SimpleItemCatalog CATALOG =
            SimpleItemCatalog.of(ItemDefine.unlimited(ItemType.CURRENCY, DEFINE_ID));

    private static Jdbc jdbc;
    private static MailboxStore mailStore;

    /** 该用户此刻在不在线：入站操作的判据就是它（生产上换成本进程的 {@code UserService}）。 */
    private final AtomicBoolean online = new AtomicBoolean();

    /** 邮箱是否可用：{@code false} = 本进程没装邮箱（离线发放必须明确拒绝）。 */
    private final AtomicBoolean mailboxEnabled = new AtomicBoolean(true);

    private ItemWriteTestFixture fixture;
    private MailboxService mailbox;
    private RecordingDispatcher dispatcher;
    private RpcServer rpc;
    private PeerCallClient client;

    @BeforeClass
    public static void openDatabase() {
        jdbc = ItemStoreTestDatabase.open(FIXTURE_DATABASE);
        mailStore = new JdbcMailboxStore(jdbc);
    }

    @AfterClass
    public static void closeDatabase() {
        jdbc = null;
        mailStore = null;
    }

    /**
     * 每个用例一套新夹具：余额快照是缓存（删库不清缓存），复用会把上一个用例的余额带进来。
     */
    @Before
    public void setUp() {
        cleanTables();
        fixture = ItemWriteTestFixture.create(jdbc, CATALOG);
        mailbox = new MailboxService(mailStore, fixture.service, fixture.snapshots::flushOwner);
        dispatcher = new RecordingDispatcher();
        UserItemWriteGate gate = new UserItemWriteGate(userId -> online.get(), dispatcher, GATE_WAIT_MS);
        Map<String, PeerCallHandler> handlers = PeerItemGrantOperation.bind(
                () -> fixture.service, "", gate, userId -> online.get(), mailDelivery());
        rpc = RpcServer.start(0, new PeerCallServer(handlers).bind());
        client = PeerCallClient.connect("127.0.0.1", rpc.port(), DEADLINE_MS);
    }

    @After
    public void tearDown() {
        if (client != null) {
            client.close();
            client = null;
        }
        if (rpc != null) {
            rpc.close();
            rpc = null;
        }
        if (dispatcher != null) {
            dispatcher.close();
            dispatcher = null;
        }
        cleanTables();
    }

    // ------------------------------------------------------------------ 用例

    /**
     * 在线：实时入包，且真的跑在该用户的串行 lane 上（不是 gRPC 线程里就地改余额）。
     *
     * <p>为什么断言执行线程：闸门的价值全在「同一用户只有一个写者」；把它改成就地执行，
     * 单线程用例照样绿，线上两个并发请求却会各自读到旧余额。
     */
    @Test
    public void onlineUserIsGrantedInTheUsersSerialLane() {
        online.set(true);

        ItemGrantReply reply = grant(ONLINE_COMMAND, ONLINE_USER);

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(ItemResult.SUCCESS.name(), reply.resultCode());
        assertEquals("成功时不该有给人看的错误说明", "", reply.message());
        assertEquals("在线发放必须投给该用户的串行 lane", List.of(ONLINE_USER), dispatcher.posted);
        assertEquals("动作要真的在那个 lane 的线程上跑", List.of("user-lane-" + ONLINE_USER),
                dispatcher.ranOn);

        fixture.flushAll();
        assertEquals("余额要真的进了库", AMOUNT, balanceOf(ONLINE_USER));
        assertEquals("在线发放不该留邮件", 0, mailCount(ONLINE_USER));
        assertEquals("一条命令只该有一条命令记录", 1, commandCount(ONLINE_USER));
    }

    /** 同 {@code commandId} 重放：应答仍是 {@code COMMITTED}（对调用方结论不变），物品只加一次。 */
    @Test
    public void replayedCommandAddsOnlyOnce() {
        online.set(true);

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, grant(ONLINE_COMMAND, ONLINE_USER).outcome());
        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, grant(ONLINE_COMMAND, ONLINE_USER).outcome());

        fixture.flushAll();
        assertEquals("重放不能重复加钱", AMOUNT, balanceOf(ONLINE_USER));
        assertEquals("重放不该多出命令记录", 1, commandCount(ONLINE_USER));
    }

    /**
     * 离线：只写一封待领邮件（库存零改动），重放不多一封，玩家登录后领取能真的拿到物品。
     *
     * <p>为什么闭环要断在「领取」而不是「邮件写进去」：跨服不碰库存是这条通道的前提，
     * 而它成立的前提是「邮件真的能领出东西来」。只断言邮件存在，等于只验证了信送到了。
     */
    @Test
    public void offlineUserFallsBackToMailAndCanClaimLater() {
        online.set(false);

        ItemGrantReply reply = grant(OFFLINE_COMMAND, OFFLINE_USER);

        assertEquals(ItemGrantReply.OUTCOME_COMMITTED, reply.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAILED, reply.resultCode());
        assertEquals("离线不该投用户串行 lane", 0, dispatcher.posted.size());

        fixture.flushAll();
        assertEquals("离线发放绝不能碰库存", 0L, balanceOf(OFFLINE_USER));
        assertEquals("离线必须写一封邮件", 1, mailCount(OFFLINE_USER));
        assertEquals("邮件幂等键必须就是本次 commandId", OFFLINE_COMMAND, sourceCommandIdOf(OFFLINE_USER));

        assertEquals("重放不该多一封邮件",
                ItemGrantReply.OUTCOME_COMMITTED, grant(OFFLINE_COMMAND, OFFLINE_USER).outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAILED, grant(OFFLINE_COMMAND, OFFLINE_USER).resultCode());
        assertEquals("重放后仍只有一封", 1, mailCount(OFFLINE_USER));

        long mailId = mailIdOf(OFFLINE_USER);
        MailboxService.ClaimResult claimed = mailbox.claim(OFFLINE_USER, mailId);
        assertEquals(MailboxService.ClaimOutcome.CLAIMED, claimed.outcome());
        fixture.flushAll();
        assertEquals("玩家登录领取后物品才入包", AMOUNT, balanceOf(OFFLINE_USER));
        assertTrue("领取必须把邮件标成已领取", mailStore.find(OFFLINE_USER, mailId).orElseThrow().claimed());
    }

    /** 离线且邮箱未启用：明确拒绝，库存与邮箱都没写（确定没执行，启用邮箱后可按原命令重试）。 */
    @Test
    public void offlineUserWithoutMailboxIsRejectedWithoutWritingAnything() {
        online.set(false);
        mailboxEnabled.set(false);

        ItemGrantReply reply = grant(OFFLINE_COMMAND, OFFLINE_USER);

        assertEquals(ItemGrantReply.OUTCOME_REJECTED, reply.outcome());
        assertEquals(PeerItemGrantOperation.RESULT_MAIL_NOT_AVAILABLE, reply.resultCode());

        fixture.flushAll();
        assertEquals(0L, balanceOf(OFFLINE_USER));
        assertEquals(0, mailCount(OFFLINE_USER));
        assertEquals("确定没执行：连命令记录都不该有", 0, commandCount(OFFLINE_USER));
    }

    // ------------------------------------------------------------------ 调用侧（照抄 PeerGameServerGateway.callUserAction）

    private ItemGrantReply grant(String commandId, long userId) {
        ItemGrantRequest request = new ItemGrantRequest(commandId, userId,
                ItemChangeReason.ACTIVITY_REWARD, "cross-server",
                List.of(new ItemGrantRequest.Row(ItemType.CURRENCY.storageName(), DEFINE_ID, AMOUNT)), null);
        ItemGrantCodec codec = new ItemGrantCodec();
        PeerCallReply reply = client.call(PeerItemGrantOperation.OPERATION, context(userId, commandId),
                codec.encodeRequest(new Object[] {request}));
        assertEquals("线上应答必须是 OK（业务结论在 payload 里）", PeerStatus.OK, reply.status());
        return (ItemGrantReply) codec.decodeReply(reply.payload());
    }

    private static Map<String, String> context(long userId, String commandId) {
        Map<String, String> context = new LinkedHashMap<>();
        context.put("crossserver.nodeId", "cross-host-1");
        context.put("crossserver.zoneId", Long.toString(userId));
        context.put("crossserver.kind", PeerItemGrantOperation.OPERATION);
        context.put("crossserver.commandId", commandId);
        context.put("crossserver.userId", Long.toString(userId));
        return context;
    }

    private Supplier<Optional<PeerMailDeliverOperation.Delivery>> mailDelivery() {
        return () -> mailboxEnabled.get() ? Optional.of(mailbox::deliver) : Optional.empty();
    }

    // ------------------------------------------------------------------ 库断言

    private long balanceOf(long userId) {
        List<Long> amounts = jdbc.query(
                "SELECT Amount FROM user_item WHERE UserId = ? AND ItemType = ? AND DefineId = ?",
                rs -> rs.getLong("Amount"), userId, ItemType.CURRENCY.storageName(), DEFINE_ID);
        return amounts.isEmpty() ? 0L : amounts.get(0);
    }

    private static int mailCount(long userId) {
        return count("SELECT COUNT(*) AS C FROM user_mail WHERE UserId = ?", userId);
    }

    private static int commandCount(long userId) {
        return count("SELECT COUNT(*) AS C FROM user_item_command WHERE UserId = ?", userId);
    }

    private static int count(String sql, long userId) {
        return jdbc.query(sql, rs -> rs.getInt("C"), userId).get(0);
    }

    private static String sourceCommandIdOf(long userId) {
        List<String> ids = jdbc.query(
                "SELECT SourceCommandId FROM user_mail WHERE UserId = ?",
                rs -> rs.getString("SourceCommandId"), userId);
        return ids.isEmpty() ? null : ids.get(0);
    }

    private static long mailIdOf(long userId) {
        List<Long> ids = jdbc.query(
                "SELECT MailId FROM user_mail WHERE UserId = ? AND SourceCommandId = ?",
                rs -> rs.getLong("MailId"), userId, sourceCommandIdOf(userId));
        assertTrue("离线发放必须留下一封邮件，实际一封都没有", !ids.isEmpty());
        return ids.get(0);
    }

    private static void cleanTables() {
        for (long userId : new long[] {ONLINE_USER, OFFLINE_USER}) {
            jdbc.update("DELETE FROM user_mail WHERE UserId = ?", userId);
            jdbc.update("DELETE FROM user_item WHERE UserId = ?", userId);
            jdbc.update("DELETE FROM user_item_command WHERE UserId = ?", userId);
            jdbc.update("DELETE FROM user_item_ledger WHERE UserId = ?", userId);
        }
    }

    // ------------------------------------------------------------------ 串行 lane

    /**
     * 替身「用户 Actor」：每个用户一条单线程 lane，<b>入队即返回</b>，由闸门等它执行完。
     *
     * <p>为什么不就地执行：就地执行会让 {@code ranOn} 变成 gRPC 线程名，
     * 「串行入队」这条承诺就测不出来了（两者的正确性差别只在并发时才暴露）。
     */
    private static final class RecordingDispatcher implements UserItemWriteGate.SerialDispatcher, AutoCloseable {

        private final Map<Long, ExecutorService> lanes = new ConcurrentHashMap<>();

        private final List<Long> posted = Collections.synchronizedList(new ArrayList<>());

        private final List<String> ranOn = Collections.synchronizedList(new ArrayList<>());

        @Override
        public ResultConst post(long userId, Runnable work) {
            posted.add(userId);
            ExecutorService lane = lanes.computeIfAbsent(userId, id -> Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "user-lane-" + id);
                thread.setDaemon(true);
                return thread;
            }));
            lane.execute(() -> {
                ranOn.add(Thread.currentThread().getName());
                work.run();
            });
            return ResultConst.SUCCESS;
        }

        @Override
        public void close() {
            lanes.values().forEach(ExecutorService::shutdownNow);
            lanes.clear();
        }
    }
}