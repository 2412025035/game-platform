package com.zyd.game.windowbench.fleet;

import com.zyd.game.windowbench.client.GameServerConnection;
import com.zyd.game.windowbench.client.MessageCodec;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.protobuf.support.ProtobufMessage;

import java.time.Duration;
import java.util.function.Consumer;

/**
 * 一个虚拟玩家：一条长连接 + 一个账号 + 一套采点。
 * <p>
 * 它是压测的<b>最小执行单元</b>：真实的承载量不是"能建多少条连接"，而是"能有多少个玩家
 * 持续地登录、跑业务、拿到结果"。所以这里把"连接 + 登录 + 业务请求 + 延迟采点"
 * 绑成一个对象，每个虚拟玩家独占一个（在自己的线程/虚拟线程里跑），互不干扰。
 *
 * <h2>为什么不共用连接</h2>
 * 一条连接上服务端的处理是串行化的（同一个会话），共用连接就测不出"多玩家并发"的效果。
 * 承载量问题本质上是"服务端能同时服务多少会话"，所以必须一玩家一连接 ——
 * 这也和生产一致。
 *
 * <h2>延迟怎么采</h2>
 * 用{@link #latency()} 这份<b>玩家私有</b>的直方图，不走共享计数器的锁。
 * 压测跑完由 {@link PlayerFleet} 统一合并。原因见 {@link FleetMetrics}。
 */
public final class VirtualPlayer implements AutoCloseable {

    private final PbCodec codec;
    private final GameServerConnection connection;
    private final FleetMetrics metrics;
    private final String account;
    /**
     * 这个玩家在舰队里的<b>序号</b>（0 起，等于 {@code --players} 的展开顺序）。
     * <p>
     * 为什么它必须由舰队显式给出，而不是从账号名里解析：账号池模式下账号是复用的固定号
     * （名字里没有序号），解析出来会是错的 —— 而"错的序号"在下游表现为
     * "分组/角色分错了"，看起来像编排写错，实际是身份来源不对。
     * <p>
     * 谁用它：多玩家交互编排（"每 N 人一组、组内第 1 人当队长"）需要它把
     * "我是 A 还是 B"确定下来。序号是<b>确定</b>的，所以同一份编排跑两遍
     * 分组完全一样 —— 这是容量结论可复现的前提。
     */
    private final int index;
    private final int zoneId;
    private final String clientVersion;
    private final Duration requestTimeout;
    private final LatencyHistogram latency = new LatencyHistogram();
    private final LatencyHistogram loginLatency = new LatencyHistogram();
    /**
     * 稳态段的业务延迟（边界之后发出的请求）。
     * <p>
     * 为什么要每个玩家自己分两份而不是事后对合并后的直方图求差：直方图求差要重建桶数组，
     * 而"最大值"没法从两个最大值里反推。玩家自己分则天然精确 ——
     * 边界判定的时刻就是记样本的时刻（误差只有比较本身，纳秒级）。
     */
    private final LatencyHistogram steadyLatency = new LatencyHistogram();

    /**
     * 稳态窗口起点的 {@code System.nanoTime()}；{@code 0} = 不分段（全部样本算爬坡段）。
     * <p>
     * 不是 volatile：每个玩家的所有请求都在它自己的那一个线程上发（见 PlayerFleet 的
     * "一个玩家一个线程"约定），所以写与读天然在同一线程内，不需要跨线程可见性。
     */
    private long steadyFromNanos;

    /**
     * @param codec          业务编解码
     * @param connection     已经建好的连接（建连的时机与并发由 {@link PlayerFleet} 控制）
     * @param metrics        全舰队共享的计数
     * @param account        账号：<b>必须唯一</b>，否则服务端会把它们当成同一个玩家
     * @param index          舰队内的序号（0 起）：多玩家交互编排靠它分组与分角色
     * @param zoneId         服编号（注意不是服外显编号）
     * @param clientVersion  客户端版本：服务端可能据此拒绝过旧版本
     * @param requestTimeout 单次请求等待上限
     */
    public VirtualPlayer(PbCodec codec, GameServerConnection connection, FleetMetrics metrics,
                         String account, int index, int zoneId, String clientVersion,
                         Duration requestTimeout) {
        this.codec = codec;
        this.connection = connection;
        this.metrics = metrics;
        this.account = account;
        this.index = index;
        this.zoneId = zoneId;
        this.clientVersion = clientVersion;
        this.requestTimeout = requestTimeout;
    }

    public String account() {
        return account;
    }

    /** 舰队内的序号（0 起）。多玩家交互编排靠它分组与分角色。 */
    public int index() {
        return index;
    }

    public int zoneId() {
        return zoneId;
    }

    public String clientVersion() {
        return clientVersion;
    }

    public Duration requestTimeout() {
        return requestTimeout;
    }

    public boolean isActive() {
        return connection.isActive();
    }

    public LatencyHistogram latency() {
        return latency;
    }

    public LatencyHistogram loginLatency() {
        return loginLatency;
    }

    /** 稳态段（边界之后）的业务延迟。 */
    public LatencyHistogram steadyLatency() {
        return steadyLatency;
    }

    /**
     * 设置稳态窗口的起点时刻（{@code System.nanoTime()} 基准）。
     * <p>
     * 必须在<b>发出第一条请求之前</b>调用，且由本玩家自己的线程调用 ——
     * 这样 {@code steadyFromNanos} 的读写都在同一线程内，不需要同步。
     * {@code PlayerFleet} 在 {@code openPlayer} 里紧接构造之后调用它。
     *
     * @param nanoTime 稳态窗口起点；0 = 不分段
     */
    public void markSteadyFrom(long nanoTime) {
        this.steadyFromNanos = nanoTime;
    }

    /**
     * 登录。<b>压测的第一个门槛</b>：能建起连接不代表能登录成功，
     * 登录本身往往是最重的一次请求（要下发大量初始化数据）。
     *
     * @return 登录响应
     * @throws LoginRejectedException 服务端明确拒绝（业务码不是 1）。这是<b>业务</b>失败，
     *                                不是压测端的问题，必须与"超时/断连"区分开
     */
    public ProtobufMessage login() throws Exception {
        long start = System.nanoTime();
        ProtobufMessage response = exchangeRaw(PbCodec.CMD_TEST_LOGIN, request -> {
            request.putString("account", account);
            request.putInt("zoneId", zoneId);
            request.putString("clientVersion", clientVersion);
        }, requestTimeout, Counting.LOGIN);
        long micros = (System.nanoTime() - start) / 1000;
        loginLatency.record(micros);

        int resultConst = response.getInt("resultConst");
        if (resultConst != PbCodec.LOGIN_RESULT_SUCCESS) {
            metrics.loginFailed();
            throw new LoginRejectedException(account, resultConst, response.getString("resultMsg"));
        }
        metrics.loginOk(micros, response.getSerializedSize());
        return response;
    }

    /**
     * 发一条业务请求并解析响应，<b>顺便采点</b>。
     * <p>
     * 脚本里的每一条业务消息都应该走这里，不要自己拼 {@code GameServerConnection.request}，
     * 否则那一条就不会进入成功率与延迟统计 —— 压测报告会静默漏掉一部分负载。
     *
     * @param cmd  命令号（例如 {@code 80_0}）
     * @param fill 填字段；可为 null 表示空请求
     */
    public ProtobufMessage exchange(String cmd, Consumer<ProtobufMessage> fill) throws Exception {
        return exchange(cmd, fill, requestTimeout);
    }

    public ProtobufMessage exchange(String cmd, Consumer<ProtobufMessage> fill, Duration timeout) throws Exception {
        long start = System.nanoTime();
        ProtobufMessage response = exchangeRaw(cmd, fill, timeout, Counting.BUSINESS);
        long now = System.nanoTime();
        long from = steadyFromNanos;
        // 边界之前记 latency（爬坡段），之后记 steadyLatency。
        // 一次比较的代价在纳秒级，相对一次网络往返可以忽略 —— 换来的是"两段各自的分位数"。
        if (from != 0 && now >= from) {
            steadyLatency.record((now - start) / 1000);
        } else {
            latency.record((now - start) / 1000);
        }
        return response;
    }

    /**
     * 发一条<b>准备阶段</b>的请求（后门/前置数据），并校验业务返回码。
     * <p>
     * 与 {@link #exchangeExpect} 的关键区别：它<b>不计入业务请求数、也不计入登录</b>。
     * 为什么需要这个区别：这类请求是"每个玩家一次"的前置操作（升级、改主线进度、造数据），
     * 量级比稳态业务小几个数量级，但单次耗时很大（要走落库/异步流程）。把它们混进业务延迟，
     * 分位数会被这一次性的重请求主导 —— 报告上的 p99 就不再是"稳态体验"了。
     * <p>
     * 但"不计入统计"<b>不等于</b>"失败可以吞"：失败照样会
     * ① 记一次失败分类与原因（报告里的"失败原因"能看出来）、② 抛异常。
     * 因为这类请求失败意味着<b>这一轮的负载根本没成立</b>（例如等级不够 → 业务命令全被拒），
     * 那必须判成前提类退化，而不是让玩家空转着产生一堆无意义的请求。
     *
     * @param cmd          命令号（例如 {@code 999_0}）
     * @param fill         填字段；可为 null 表示空请求
     * @param resultField  返回码字段名
     * @param successValue 成功值
     */
    /**
     * 发一条<b>不计入任何指标</b>的请求，<b>不校验</b>返回码。
     * <p>
     * 它存在的理由是"轮询等待"这一类请求：脚本在等某个状态落地（建队后等 {@code 80_0}
     * 不再回 {@code 176005}、退队后等它归零）时，会连着发若干条同样的请求，
     * 其中<b>预期内</b>的失败码（正是要等的那个状态）占绝大多数。
     * <p>
     * <b>为什么不能沿用 {@link #exchange}</b>（2026-09-22 改）：{@code exchange} 会把每一次
     * 轮询都记成一次<b>业务请求 + 传输成功</b>。于是一条返回 {@code 176005}
     * （"你还没在队里"，正是等待期间该看到的东西）的轮询会被算成一次成功请求 ——
     * 后果是两处同时失真：吞吐被等待次数抬高（等得越久数字越好看），
     * 业务成功率被这些"必然发生"的失败垫高。实测 {@code sworn-write} 稳态每轮
     * 要建队/退队各一次，等待轮询占到该脚本请求数的<b>一半以上</b>，
     * 所以这个失真不是小数点级别。
     * <p>
     * <b>不计入指标不等于失败可以吞</b>：超时/断连/协议错<b>照样</b>会记失败分类并抛出
     * （见 {@link #exchangeRaw}），因为那说明连接真的有问题，不是"还没等到"。
     * 业务返回码由调用方自己判定，判定失败就抛 —— 与
     * {@link #exchangeSetupExpect} 的区别只在于"这里不预设成功码是多少"。
     *
     * @param cmd  命令号（例如 {@code 80_0}）
     * @param fill 填字段；可为 null 表示空请求
     */
    public ProtobufMessage exchangeSetup(String cmd, Consumer<ProtobufMessage> fill) throws Exception {
        return exchangeRaw(cmd, fill, requestTimeout, Counting.SETUP);
    }

    public ProtobufMessage exchangeSetupExpect(String cmd, Consumer<ProtobufMessage> fill,
                                               String resultField, int successValue) throws Exception {
        ProtobufMessage response = exchangeRaw(cmd, fill, requestTimeout, Counting.SETUP);
        int actual = response.getInt(resultField);
        if (actual != successValue) {
            metrics.failure(FleetMetrics.FailureKind.BUSINESS);
            BusinessRejectedException rejection = new BusinessRejectedException(account, cmd, actual);
            metrics.recordFailureCause("准备请求被拒: " + rejection.summary());
            throw rejection;
        }
        return response;
    }

    /**
     * 发一条业务请求，<b>只在返回码字段真的在场时才校验</b>。
     * <p>
     * 用于服务端"成功路径不写返回码、失败路径才写"的命令（实测是 {@code 80_16}，
     * 见 {@code SwornReadPath#runReadPath} 的说明）。判定是
     * {@code hasValue(resultField) && resultConst != successValue} ——
     * 字段缺失视为成功，字段在场且不是成功值则按业务失败处理。
     * <p>
     * 为什么不能直接换成不校验的 {@link #exchange}：那样会把失败路径真的写进来的错误码
     * （例如 {@code 176005}）也当成成功，玩家会带着错误前提继续跑，报告却显示"干净"——
     * 这正是本工程明令禁止的"静默吞掉失败"。
     * <p>
     * {@code hasValue} 对解码后的响应语义是"该字段出现在报文字节里"
     * （{@code ReadOnlyProtobufMessage.hasValue} → {@code DynamicMessageUtil.hasField}），
     * 所以"服务端没写"和"服务端写了 0"能被区分开 —— 这一点是这个方法成立的前提。
     *
     * @param resultField  返回码字段名（通常是 {@code resultConst}）
     * @param successValue 成功值
     */
    public ProtobufMessage exchangeExpectIfPresent(String cmd, Consumer<ProtobufMessage> fill,
                                                   String resultField, int successValue) throws Exception {
        ProtobufMessage response = exchange(cmd, fill);
        if (!response.hasValue(resultField)) {
            return response;
        }
        int actual = response.getInt(resultField);
        if (actual != successValue) {
            metrics.failure(FleetMetrics.FailureKind.BUSINESS);
            BusinessRejectedException rejection = new BusinessRejectedException(account, cmd, actual);
            metrics.recordFailureCause(rejection.summary());
            throw rejection;
        }
        return response;
    }

    /**
     * 请求在统计上算什么。三类必须分开，混在一起会互相污染：
     * <ul>
     *   <li>{@code BUSINESS} —— 稳态业务请求，进吞吐与业务延迟分位数；</li>
     *   <li>{@code LOGIN} —— 登录，单独统计（它是最重的一次请求，混进来会掩盖业务路径）；</li>
     *   <li>{@code SETUP} —— 前置准备（后门造数据），既不是业务也不是登录。</li>
     * </ul>
     */
    private enum Counting {
        BUSINESS, LOGIN, SETUP
    }

    /**
     * 发一条请求并校验业务返回码。{@code resultConst != successValue} 记为业务失败并抛错。
     *
     * @param resultField  返回码字段名（通常是 {@code resultConst}）
     * @param successValue 成功值
     */
    public ProtobufMessage exchangeExpect(String cmd, Consumer<ProtobufMessage> fill,
                                          String resultField, int successValue) throws Exception {
        ProtobufMessage response = exchange(cmd, fill);
        int actual = response.getInt(resultField);
        if (actual != successValue) {
            metrics.failure(FleetMetrics.FailureKind.BUSINESS);
            BusinessRejectedException rejection = new BusinessRejectedException(account, cmd, actual);
            // 记的是去掉账号的那一行：账号每轮都不同，带上它去重就形同虚设，
            // 20 条样本会被 20 个账号占满，而真正要看的 "哪个 cmd + 哪个返回码" 反而看不出来。
            metrics.recordFailureCause(rejection.summary());
            throw rejection;
        }
        return response;
    }

    /**
     * 不采点的原始交换：只做"编码 → 发送 → 等响应 → 解码"。
     * <p>
     * 三类请求走同一个方法、由 {@link Counting} 决定统计口径（见那里的说明）。
     * 注意失败分类（超时/断连/协议错）与失败原因<b>始终</b>会记 —— 无论哪一类，
     * 因为"准备阶段失败了"同样是必须被看见的信息。
     *
     * @param counting 这条请求在统计上算什么
     */
    private ProtobufMessage exchangeRaw(String cmd, Consumer<ProtobufMessage> fill, Duration timeout,
                                       Counting counting) throws Exception {
        ProtobufMessage request = codec.newRequest(cmd);
        if (fill != null) {
            fill.accept(request);
        }
        byte[] payload = codec.encode(request);
        int wireBytes = MessageCodec.frameSize(cmd, payload.length);
        switch (counting) {
            case BUSINESS -> metrics.attempt(wireBytes);
            case LOGIN -> metrics.loginAttempt(wireBytes);
            case SETUP -> {
                // 前置准备既不计业务也不计登录：它是一次性的造数据，混进任何一边都会让那一边失真。
            }
        }

        MessageCodec.Frame frame;
        try {
            frame = connection.request(cmd, payload, timeout);
        } catch (Exception e) {
            metrics.failure(FleetMetrics.classify(e));
            throw e;
        }

        ProtobufMessage response;
        try {
            response = codec.decodeResponse(cmd, frame.payload());
        } catch (RuntimeException e) {
            metrics.failure(FleetMetrics.FailureKind.PROTOCOL);
            throw e;
        }
        if (counting == Counting.BUSINESS) {
            metrics.success(frame.payloadLength(), 0L);
        }
        return response;
    }

    @Override
    public void close() {
        connection.close();
    }

    /**
     * 服务端明确拒绝了登录。属于<b>业务</b>结果，需要人去看（账号被占、服已满、版本过旧等），
     * 不该被当成压测端的 bug 去查。
     */
    public static final class LoginRejectedException extends Exception {
        private static final long serialVersionUID = 1L;

        private final int resultConst;
        private final String resultMsg;

        LoginRejectedException(String account, int resultConst, String resultMsg) {
            super("登录被拒绝: account=" + account + ", resultConst=" + resultConst
                    + ", resultMsg=" + resultMsg);
            this.resultConst = resultConst;
            this.resultMsg = resultMsg;
        }

        /**
         * 不含账号的摘要，专用于失败原因去重。
         * <p>
         * 账号每轮、每个玩家都不同，用它去重等于不去重：样本表会被一堆只差账号的同一行占满，
         * 而真正要看的 {@code resultConst} / {@code resultMsg} 反而被挤掉。
         */
        public String summary() {
            return "登录被拒绝: resultConst=" + resultConst + ", resultMsg=" + resultMsg;
        }
    }

    /**
     * 业务返回码不是成功值。
     */
    public static final class BusinessRejectedException extends Exception {
        private static final long serialVersionUID = 1L;

        private final String cmd;
        private final int resultConst;

        BusinessRejectedException(String account, String cmd, int resultConst) {
            super("业务返回非成功码: account=" + account + ", cmd=" + cmd + ", resultConst=" + resultConst);
            this.cmd = cmd;
            this.resultConst = resultConst;
        }

        /**
         * 业务返回码。
         * <p>
         * 脚本里需要按码分支时用它：例如"还没加入小队"值得等它异步生效，
         * 而"业务未开放 / 创建条件不满足"重试多少次都一样 —— 必须能区分这两种。
         */
        public int resultConst() {
            return resultConst;
        }

        /**
         * 不含账号的摘要，专用于失败原因去重（理由见 {@link LoginRejectedException#summary()}）。
         * 保留 cmd 与返回码：这两者一组合，基本就能定位是哪条业务路径、被什么条件拒绝。
         */
        public String summary() {
            return "业务返回非成功码: cmd=" + cmd + ", resultConst=" + resultConst;
        }
    }
}
