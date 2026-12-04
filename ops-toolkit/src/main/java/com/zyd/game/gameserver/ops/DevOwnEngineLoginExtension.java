package com.zyd.game.gameserver.ops;

import java.util.concurrent.atomic.AtomicInteger;

import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.Extension;
import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.event.Subscribe;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionCloseEvent;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.protobuf.support.Message;
import com.zyd.game.protobuf.support.ProtobufMappingPool;
import com.zyd.game.protobuf.support.ProtobufMappingPool.ProtobufMappingType;
import com.zyd.game.protobuf.support.ProtobufMessage;

/**
 * 自有引擎上的<b>登录链路探针扩展</b>：只证明「请求进得来、能置已验证、能回包、关会话有事件」，
 * <b>不承载任何业务</b>（dev 专用，不写进生产装配）。
 *
 * <p><b>为什么要单独写一个扩展，而不是直接把 {@code UserExtension} 换签名</b>：
 * {@code UserExtension} 现在挂在<b>外部引擎</b>的 {@code <ExtensionFactory>} 上，改成自有引擎的
 * {@code Extension} 基类之后外部引擎就加载不了它 —— 那会把现有唯一能跑通的端到端链路
 * （外部引擎侧的生命周期/并发探针）一起弄断。B 步的正确切法是
 * <b>先证明机制、再搬业务</b>：本类把「自有引擎侧的 5 条机制」跑通，业务迁移（把
 * {@code UserHandler} 的类型换成 engine-api）才有可对照的基准。
 *
 * <p><b>它覆盖的 5 条机制</b>（每条都有进程内计数，探针据此断言）：
 * <ol>
 *   <li>{@code @ListenCmdPbRequest} 注册与分发（{@code 0_0}）；</li>
 *   <li>PB 请求按字段名读（{@code account} / {@code zoneId}），与外部侧同名同义；</li>
 *   <li>{@code ServerContext#completeLogin} 把会话置为已验证（登录命令必须用 {@code Session} 参数）；</li>
 *   <li>业务命令（{@code 0_3}）用 {@code SessionIdentifier} 参数 —— 未登录会被拒，登录后才到得了；</li>
 *   <li>{@code @Subscribe SessionCloseEvent} 在断线时被投递。</li>
 * </ol>
 *
 * <p><b>为什么覆写 {@code setServerContext}</b>：{@code Extension} 把 {@code server} 做成私有字段、
 * 没有访问器，而登录处理必须调 {@code completeLogin}。覆写只为<b>保存</b>引用（不主动调用它），
 * 这是不改 engine-api 的最小做法。若将来 engine-api 提供 protected 访问器，这里可以删掉。
 *
 * <p><b>并发</b>：监听方法在会话串行上下文里被调用（同一会话不并发）；计数字段是
 * {@link AtomicInteger}，因为探针线程与引擎线程会同时读。{@code lastXxx} 用 {@code volatile}
 * 只是为了让探针读到「最后一次」的值，不承担同步语义。
 */
public final class DevOwnEngineLoginExtension extends Extension {

    /** 探针约定的 userId：真业务是数据库生成的，这里用一个不会被误当成真账号的固定值。 */
    static final long PROBE_USER_ID = 1_700_999_001L;

    /** 踢人延迟：留一点时间让响应先写出去（真业务是 {@code KICK_OUT_DELAY_MS}）。 */
    static final int KICK_DELAY_MS = 200;

    /** 探针约定的关闭原因：用来断言「原因原样进了 SessionCloseEvent」。 */
    static final String KICK_REASON = "probe_kick";

    static final AtomicInteger LOGIN_TEST_CALLS = new AtomicInteger();
    static final AtomicInteger BEHAVIOR_CALLS = new AtomicInteger();
    static final AtomicInteger BEHAVIOR_REJECTED = new AtomicInteger();
    static final AtomicInteger CLOSE_EVENTS = new AtomicInteger();

    /** 会话 lane 串行化验证：提交数 / 完成数 / 同时在跑的最大值 / 执行顺序 / 执行线程名。 */
    static final int LANE_TASK_COUNT = 20;
    static final AtomicInteger LANE_TASKS_DONE = new AtomicInteger();
    static final AtomicInteger LANE_IN_FLIGHT = new AtomicInteger();
    static final AtomicInteger LANE_MAX_IN_FLIGHT = new AtomicInteger();
    static final java.util.List<Integer> LANE_ORDER = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final java.util.concurrent.atomic.AtomicReference<String> LANE_THREAD =
            new java.util.concurrent.atomic.AtomicReference<>();

    static volatile String lastAccount;
    static volatile int lastZoneId;
    static volatile boolean validatedAtLogin;
    static volatile String lastCloseReason;

    private ServerContext serverContext;

    /** 运行时引擎（用于「关闭会话」这条引擎能力）：{@code ServerContext} 的实现就是它。 */
    private com.zyd.game.engine.GameServerEngine engine;

    /**
     * 引擎按类名反射创建，<b>构造签名必须是 {@code (int id)}</b>：
     * {@code ExtensionManager.createExtensionInstance} 用的是
     * {@code getDeclaredConstructor(int.class)}（2026-10-30 实测，`extension.yaml` 里那句
     * 「无参构造」是错的 —— 无参会报 {@code NoSuchMethodException: <init>(int)}）。
     * id 由配置里的 {@code extensions[].id} 传入。
     */
    public DevOwnEngineLoginExtension(int id) {
        super(id);
    }

    @Override
    public void setServerContext(ServerContext server) {
        this.serverContext = server;
        if (server instanceof com.zyd.game.engine.GameServerEngine) {
            this.engine = (com.zyd.game.engine.GameServerEngine) server;
        }
        super.setServerContext(server);
    }

    @Override
    public void init() {
        EngineLogger.defaultLog.info("<DevOwnEngineLoginExtension> init");
    }

    @Override
    public void destroy() {
        EngineLogger.defaultLog.info("<DevOwnEngineLoginExtension> destroy");
    }

    /** 测试登录：最后参数用 {@link Session} —— 这条命令本身在「未验证」会话上到达。 */
    @ListenCmdPbRequest("0_0")
    public void onLoginTest(String cmd, Message requestMsg, Session session) {
        String account = requestMsg.getString("account");
        int zoneId = requestMsg.getInt("zoneId");
        LOGIN_TEST_CALLS.incrementAndGet();
        lastAccount = account;
        lastZoneId = zoneId;

        // 置已验证（+ 有 UDP 端点时签发认领凭证；本探针只有 TCP，返回 null）。
        byte[] udpTicket = serverContext.completeLogin(session);
        validatedAtLogin = session.isValidated();
        if (udpTicket != null) {
            EngineLogger.defaultLog.info("<DevOwnEngineLoginExtension> udp ticket issued, bytes={}", udpTicket.length);
        }

        Message response = ProtobufMessage.create(
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, cmd));
        response.putInt("resultConst", 1);
        response.putString("resultMsg", "success");
        response.putLong("userId", PROBE_USER_ID);
        sendCmdPbResponse(cmd, response, session);

        // 会话 lane 串行化验证（T05-E 第一片的前置：lane 能不能替代 userjob 的「同一会话串行」）。
        submitLaneTasks(session.getSessionIdKey(), LANE_TASK_COUNT);
    }

    /**
     * 往<b>同一条会话</b>的 lane 上提交 N 个任务，记录「同时在跑几个」与执行顺序。
     *
     * <p><b>为什么每个任务里 sleep 2ms</b>：不制造重叠窗口的话，「最大并发 = 1」可能只是碰巧
     * （20 个任务串行跑完只要几微秒）。sleep 让「如果 lane 其实是并发执行」这件事必然暴露出来。
     *
     * <p><b>为什么从监听方法里提交</b>：监听方法本身就在这条会话的 lane 上执行，
     * 从这里再提交能同时验证「lane 内部再入队不会死锁」（{@code submitCritical} 只入队不阻塞）。
     */
    /**
     * 敏感性验证开关：把任务提交到普通线程池而不是会话 lane。
     *
     * <p>用途只有一个：证明探针的「最大并发 = 1 / FIFO」判据真的能发现"没有串行化"，
     * 而不是恒真。正常跑不要开（{@code -Dprobe.lane.usePool=true} 会让探针按预期失败）。
     */
    private static final boolean USE_POOL = Boolean.getBoolean("probe.lane.usePool");

    private static final java.util.concurrent.ExecutorService POOL =
            java.util.concurrent.Executors.newFixedThreadPool(4);

    private void submitLaneTasks(int sessionIdKey, int count) {
        com.zyd.game.engine.api.SessionRequestExecutor lane = serverContext.sessionRequestExecutor();
        for (int i = 0; i < count; i++) {
            final int seq = i;
            Runnable task = () -> {
                int now = LANE_IN_FLIGHT.incrementAndGet();
                LANE_MAX_IN_FLIGHT.accumulateAndGet(now, Math::max);
                LANE_THREAD.compareAndSet(null, Thread.currentThread().toString());
                LANE_ORDER.add(seq);
                try {
                    Thread.sleep(2L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } finally {
                    LANE_IN_FLIGHT.decrementAndGet();
                    LANE_TASKS_DONE.incrementAndGet();
                }
            };
            if (USE_POOL) {
                POOL.submit(task);
            } else {
                lane.submitCritical(sessionIdKey, task);
            }
        }
    }

    /**
     * 业务命令：验证「踢人链路」的三件事（B2-b 需要的能力）。
     *
     * <p><b>为什么参数写 {@link Session} 而不是 {@link SessionIdentifier}</b>：
     * `ListenCmdPbRequest` 的 javadoc 说「其余业务命令用 {@code SessionIdentifier}，未登录会被拒」，
     * 但引擎实现是
     * {@code method.invoke(instance, cmd, message, recipient.getPropValue(lastParameterType))} ——
     * 对 {@code SessionIdentifier} 取的是<b>会话属性</b>，而没人往会话里放过这个属性，
     * 于是业务方法收到的会话参数是 {@code null}（2026-10-30 实测，本方法一开始就 NPE）。
     * 所以这里改用 {@code Session} 并在方法内<b>自己</b>校验 {@code isValidated()}：
     * 判据仍然成立（未登录的会话到不了「已处理」），只是防线从分发器挪进了方法。
     * 引擎侧的修法（分发器对 {@code SessionIdentifier} 传会话本身）属于另一会话的改动范围。
     */
    @ListenCmdPbRequest("0_3")
    public void onUserBehavior(String cmd, Message requestMsg, Session session) {
        if (!session.isValidated()) {
            BEHAVIOR_REJECTED.incrementAndGet();
            return;
        }
        BEHAVIOR_CALLS.incrementAndGet();

        // ① 业务 User 当收件人回一条（按 sessionIdKey 解析）
        ProbeSessionUser user = new ProbeSessionUser(PROBE_USER_ID, session.getSessionIdKey(),
                session.getRegisterTimeNS());
        Message response = ProtobufMessage.create(
                ProtobufMappingPool.instance.getMsgClsName(ProtobufMappingType.RESPONSE, cmd));
        sendCmdPbResponse(cmd, response, user);

        // ② 延迟关闭（模拟踢人：先让上面的响应写出去，再关）
        if (engine != null) {
            engine.getTransportManager().closeSessionAsyn(user, KICK_REASON, KICK_DELAY_MS);
        }
    }

    /** 会话关闭：引擎把 {@code SessionCloseEvent} 投到事件总线，扩展靠 {@code @Subscribe} 接。 */
    @Subscribe
    public void onSessionClose(SessionCloseEvent event) {
        CLOSE_EVENTS.incrementAndGet();
        lastCloseReason = event.reason;
    }
}
