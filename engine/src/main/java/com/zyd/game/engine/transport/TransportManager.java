package com.zyd.game.engine.transport;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.core.LifecycleStage;
import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.message.Response;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.session.SessionImpl;
import com.zyd.game.engine.config.EngineConfigYaml;
import com.zyd.game.engine.core.ListCommand;
import com.zyd.game.engine.transport.kcp.KcpAead;
import com.zyd.game.engine.transport.kcp.KcpNettyEngine;
import com.zyd.game.engine.transport.kcp.KcpSessionKeyRegistry;
import com.zyd.game.engine.transport.tcp.TCPNettyEngine;
import com.zyd.game.engine.transport.udp.UdpClaimRegistry;
import com.zyd.game.engine.transport.udp.UdpNettyEngine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 传输层管理器（引擎命令链上的一个 {@link ListCommand}）：持有并驱动<b>具体传输引擎</b>，
 * 同时把"发响应 / 关会话 / 查会话"这几个动作转发给处理器。
 *
 * <p>
 * <b>为什么叫 Manager 而不是 TCPTransport</b>：它的职责是"管理传输引擎"而不是"自己是 TCP"。
 * 类里唯一与具体协议相关的地方是 {@link #createTransportEngine}；其余方法
 * （{@code sendResponse} / {@code closeSessionAsyn} / {@code getSession} / 计数）都对引擎
 * 类型无感。旧名字里的 "TCP" 会让人以为"换 WebSocket 要改这个类"，
 * 而实际上换传输只需要改 {@link #createTransportEngine} 的返回值。
 *
 * <p>
 * <b>可以同时驱动多个传输引擎（2026-10-14）</b>：{@link #createTransportEngines} 读
 * {@code transport.yaml} 的 {@code transportEngines} 列表，每项 = 一个<b>监听端点</b>
 * （{@code className} + {@code port} + 可选的 {@code tls}），按全限定类名反射创建、
 * <b>全部</b>绑各自的端口。典型用法就是"TCP 一个端口 + WebSocket 一个端口同时对外服务"，
 * 以及"一个明文端点 + 一个加密端点"（{@code tls} 是<b>逐端点</b>的，见 {@link TransportEndpoint}）。
 * 列表为空 = 没配 → 单个 TCP 引擎、端口取 {@code tcpServerPort}（与改造前一致）。
 *
 * <p>
 * <b>为什么是列表而不是一个类名</b>：单个类名只能表达"二选一"，而两种协议共存是常态
 * （网页端走 WS、客户端走 TCP）。代价是"发响应时要找对引擎"，见 {@link #sendResponse}。
 *
 * <p>
 * 这里曾经是<b>硬编码</b> {@code new TCPNettyEngine(server)}，于是配置里的
 * {@code transportEngine.className} 是<b>死配置</b>（零调用点）：示例写着
 * {@code WebSocketNettyEngine}，看起来完全正常，但那条路径不可达 ——
 * 正是本仓库反复强调的"配了不生效"。现在配置与装配一致，由
 * {@code TransportEngineSelectionTest} 守住（配了必须真的创建成那个类）。
 *
 * <p>
 * <b>生命周期</b>：{@link #_beforeExecuteOnce()} 在<b>启动期</b>创建全部引擎并逐个挂进本命令的
 * 子链（所以每个引擎的启停顺序都由本命令的 {@link LifecycleStage#TRANSPORT} 阶段决定，
 * 回滚时<b>逆序</b>关闭）；{@link #sendResponse} 等方法在引擎创建之前调用会打到空列表上
 * （不会 NPE：请求不可能在这之前到达，因为端口还没绑）—— 而"空列表"的两种处置
 * （不在链上 → 抛；链上但没启动 → 只告警）见 {@link #sendResponse} 的注释。
 *
 * @see TCPNettyEngine
 * @see com.zyd.game.engine.transport.websocket.WebSocketNettyEngine
 * @see com.zyd.game.engine.transport.udp.UdpNettyEngine
 * @see com.zyd.game.engine.transport.kcp.KcpNettyEngine
 * @see AbstractTransportEngine
 */
public class TransportManager extends ListCommand {
    /**
     * 认领窗口的建议下限（毫秒）。判据来自实测，不是凭猜测：
     * {@code claimTimeoutMS} 必须大于"客户端一轮认领的重试预算"（常见 3 次 × 3s = 9s），
     * 取 10s = 9s 预算 + 1s 余量。20% 丢包下实测：5s → 6 次 EXPIRED，10s → 0 次。
     * <p>
     * <b>只是告警阈值，不是校验</b>：配小了只会让弱网下的认领更容易失败，不会让服务起不来 ——
     * 因此不能像 {@code claimTimeoutMS <= 0} 那样启动期失败（那条已经由 {@code UdpConfig} 挡住）。
     */
    static final int RECOMMENDED_MIN_CLAIM_TIMEOUT_MS = 10_000;

    private final GameServerEngine server;
    /**
     * 本次启动实际创建的传输引擎，按配置顺序。
     * <p>
     * 不用 {@code null} 表示"还没创建"：那样 {@link #sendResponse} 会在启动期窗口里 NPE，
     * 而"没有引擎可发"本来就是合法的中间状态（空列表 = 没人收）。见类注释。
     */
    private List<AbstractTransportEngine> transportEngines = Collections.emptyList();

    /**
     * 会话 → 引擎归属索引（P1-4，2026-12-07）。由 {@code SessionOwnershipListener} 维护
     * （会话建立时 put、关闭时按"同一会话对象"remove）。
     * <p>
     * 只在 {@link #findOwner} 里读；热路径从"遍历引擎"降到"一次哈希查找 + 一次值语义校验"。
     */
    private final ConcurrentHashMap<Integer, Owner> ownerBySessionId = new ConcurrentHashMap<>();

    /**
     * UDP 会话认领凭证登记表；<b>{@code null} = 本引擎没有 UDP 端点</b>。
     * <p>
     * 与 {@link #transportEngines} 同一处置：只在 {@link #_beforeExecuteOnce()} 里写一次，
     * 读发生在启动之后（那些线程由 {@code start()} 创建，happens-before 由线程启动建立）。
     */
    private UdpClaimRegistry udpClaimRegistry;

    /**
     * 每会话 KCP 密钥登记表；<b>{@code null} = 没有任何 KCP 端点启用 {@code perSessionKeys}</b>。
     * <p>
     * 与 {@link #udpClaimRegistry} 同一处置：只在 {@link #_beforeExecuteOnce()} 里写一次。
     */
    private KcpSessionKeyRegistry kcpSessionKeyRegistry;

	public TransportManager(GameServerEngine server) {
        this.server = server;
    }

	/**
	 * 本命令链整体占据传输层阶段。
	 * <p>
	 * 必须覆盖：{@link ListCommand} 默认返回 {@link LifecycleStage#COMPOSITE}（"自身不占阶段"），
	 * 而本类是被当作**普通命令**放进引擎命令链的，不覆盖就会排在所有东西之后启动。
	 */
	@Override
	public LifecycleStage stage() {
		return LifecycleStage.TRANSPORT;
	}

	/**
	 * 按 {@code transport.yaml} 的 {@code transportEngines} 列表创建<b>全部</b>传输引擎。
	 * <p>
	 * <b>包内可见</b>（不是 private）：{@code TransportEngineSelectionTest} 直接调用它来验证
	 * "配了真的生效、配错真的报错"。这一步只<b>构造</b>引擎、不绑定端口
	 * （绑定发生在引擎的 {@code execute()} 里），所以可以在不起服务器的前提下测。
	 *
	 * <p>
	 * <b>默认值</b>：列表为空（没配）→ 单个 {@link TCPNettyEngine}，端口取
	 * {@code tcpServerPort}。这是改造前的行为，保持向后兼容。
	 *
	 * <p>
	 * <b>两个必须在启动期就报出来的配置错误</b>（不要留到 Netty 的 {@code bind()}）：
	 * <ul>
	 * <li><b>没写 {@code port}</b>（{@code null}）：两个端点都回落到 {@code tcpServerPort}
	 * 会让第二个报 {@code Address already in use} —— 那个报错指向网络层，看不出是配置问题。
	 * 注意 {@code port: 0} 是<b>合法</b>的（OS 分配临时端口，本地起服务与用例用它），
	 * 所以这里区分"没写"与"写了 0"：前者报错，后者放行。</li>
	 * <li><b>两个端点配了同一个端口</b>：一个端口只能绑一个引擎，直接指名是第几项重复。</li>
	 * </ul>
	 *
	 * @param server 运行时门面（引擎构造器需要它取配置与建会话表）
	 * @return 至少一个引擎，顺序与配置一致
	 */
	static List<AbstractTransportEngine> createTransportEngines(GameServerEngine server) {
		List<EngineConfigYaml.TransportEngineConfigYaml> configured = server.getConfig().getTransportEngines();
		if (configured.isEmpty()) {
			return Collections.singletonList(createTransportEngine(server, TCPNettyEngine.class,
					new TransportEndpoint("默认（未配置 transportEngines）", server.getConfig().getTCPSeverPort(), null, null, null)));
		}
		// 【差集告警】配了 transportEngines 之后，engine.yaml 的 tcpServerPort 不再被任何端点读取。
		// 只告警、不失败：它可能只是模板里遗留的占位值（基准工具的配置就是这么写的），
		// 而"因为一个不生效的键拒绝启动"会让升级变成一次事故。
		String unusedPort = describeUnusedTcpServerPort(server.getConfig().getTCPSeverPort(), configured.size());
		if (unusedPort != null) {
			EngineLogger.defaultLog.warn("<TransportManager> {}", unusedPort);
		}

		List<AbstractTransportEngine> engines = new ArrayList<AbstractTransportEngine>(configured.size());
		// 【先校验全部端口的合法性，再创建引擎】顺序有讲究：创建引擎会反射构造、申请额度，
		// 一半成功一半失败时调用方拿到的是一个"半个引擎列表"。而端口/块归属这类纯配置错误
		// 完全可以在动手之前判掉 —— 顺带让它成为可直接断言的纯函数（{@link #checkPorts}）。
		checkPorts(configured);
		for (int i = 0; i < configured.size(); i++) {
			EngineConfigYaml.TransportEngineConfigYaml entry = configured.get(i);
			String where = "transportEngines[" + i + "]";
			Class<? extends AbstractTransportEngine> engineClass = resolveTransportEngineClass(entry.getClassName());
			// udp 块只对 UDP 端点有意义。配在别的端点上必须【启动期失败】而不是忽略：
			// 两个端点的配置形状看起来一模一样（都是 className + port + 一个可选块），
			// 静默忽略就是"配了不生效"—— 运维以为调大了 UDP 的接收上限，实际读的是 TCP 端点。
			if (entry.getUdp() != null && !UdpNettyEngine.class.isAssignableFrom(engineClass)) {
				throw new IllegalStateException("<TransportManager> " + where + " 配了 udp 块，但它的 className 不是 "
						+ UdpNettyEngine.class.getName() + "（实际=" + engineClass.getName() + "）："
						+ "udp 块只对 UDP 端点有意义，配在别的端点上就是「配了不生效」。"
						+ "请把它移到 UDP 端点，或删掉这一段。");
			}
			// kcp 块只对 KCP 端点有意义（与 udp 块同一条判据：配了不生效必须启动期失败，
			// 因为两个端点的配置形状看起来一模一样）。
			if (entry.getKcp() != null && !KcpNettyEngine.class.isAssignableFrom(engineClass)) {
				throw new IllegalStateException("<TransportManager> " + where + " 配了 kcp 块，但它的 className 不是 "
						+ KcpNettyEngine.class.getName() + "（实际=" + engineClass.getName() + "）："
						+ "kcp 块只对 KCP 端点有意义，配在别的端点上就是「配了不生效」。"
						+ "请把它移到 KCP 端点，或删掉这一段。");
			}
			// 【tls 块配在 KCP 端点上 → 启动期失败】（与裸 UDP 同一条红线）
			// TLS 只在 TCP / WebSocket 上生效；KCP 端点的加密走 kcp.aead（AES-256-GCM，默认关闭）。
			// 静默忽略的后果与裸 UDP 完全一样：端点实际跑明文，而部署的人以为它加密了。
			if (entry.getTls() != null && KcpNettyEngine.class.isAssignableFrom(engineClass)) {
				throw new IllegalStateException("<TransportManager> " + where + " 配了 tls 块，但它是 KCP 端点"
						+ "（" + KcpNettyEngine.class.getSimpleName() + "）：TLS 只在 TCP / WebSocket 上生效，"
						+ "KCP 端点的加密请用 kcp.aead 那一段（AES-256-GCM，默认关闭、配了就必须生效）。"
						+ "若在这里静默忽略，这条端点会跑明文，"
						+ "而部署的人以为它加密了（端口开着、包也能收发，从外部看不出区别）。"
						+ "请删掉这个端点的 tls 块，换成 kcp.aead 配置，或把它换成 TCP / WebSocket 端点。");
			}
			// 【tls 块配在 UDP 端点上 → 启动期失败】（2026-10-19 加，TLS 的红线）
			// 这是"配了不生效"里最危险的一种：`AbstractTransportEngine` 的构造器会**照常建出**
			// SslContext（所以证书写错也会报错，看起来一切正常），但
			// `NettyDatagramTransportEngine` **从不**把 SslHandler 插进管线 —— 于是这条端点
			// 实际跑的是**明文**。从外部完全看不出来（端口开着、包也能收发），
			// 而部署的人以为"这条通道加密了"。
			// 为什么不能像 udp 块那样只告警：仓库约定"配了就必须生效，绝不静默退回明文"，
			// 而这里退回的正是明文。所以按红线处置 —— 失败，并指名是哪个端点的哪个键。
			if (entry.getTls() != null && UdpNettyEngine.class.isAssignableFrom(engineClass)) {
				throw new IllegalStateException("<TransportManager> " + where + " 配了 tls 块，但它是 UDP 端点"
						+ "（" + UdpNettyEngine.class.getSimpleName() + "）：TLS 只在 TCP / WebSocket 上生效，"
						+ "裸 UDP 没有传输层加密；需要加密的实时通道请改用 KCP 端点并配置 kcp.aead。"
						+ "若在这里静默忽略，这条端点会跑明文，"
						+ "而部署的人以为它加密了（端口开着、包也能收发，从外部看不出区别）。"
						+ "请删掉这个端点的 tls 块（改用防火墙/专线保护，或换成 KCP + kcp.aead），"
						+ "或把它换成 TCP / WebSocket 端点。");
			}
			// tls 为 null（没写 tls 块）= 明文。TLS 上下文的构造在引擎构造器里，
			// 所以证书配错会在这一行就抛出来 —— 那时一个端口都还没绑。
			// 出站压缩：取值非法必须在启动期失败（SnakeYAML 绑定期只会报"Cannot create property"，
			// 看不出是哪个键写错），且要在建引擎之前 —— 那时还一个端口都没绑。
			if (entry.getCompression() != null) {
				try {
					entry.getCompression().validate();
				} catch (IllegalArgumentException e) {
					throw new IllegalStateException("<TransportManager> " + where + " 的 compression 配置非法："
							+ e.getMessage(), e);
				}
			}
			engines.add(createTransportEngine(server, engineClass,
					new TransportEndpoint(where, entry.getPort(), entry.getTls(), entry.getUdp(), entry.getKcp(),
							entry.getCompression())));
		}
		return engines;
	}

	/**
	 * 端口的合法性校验（<b>纯函数</b>，不创建任何引擎、不碰网络）。
	 * <p>
	 * 三条规则：
	 * <ol>
	 *   <li><b>必须显式写 port</b>：{@code null} 会让两个端点都回落到 {@code tcpServerPort}，
	 *       第二个报 {@code Address already in use} —— 那个报错指向网络层，看不出是配置问题。
	 *       注意 {@code port: 0} 是<b>合法</b>的（OS 分配临时端口），所以区分"没写"与"写了 0"；</li>
	 *   <li><b>不能为负</b>；</li>
	 *   <li><b>同端口只在"相关端点都声明 reusePort"时合法</b>：那正是 {@code SO_REUSEPORT} 的用途
	 *       （多个 DatagramChannel 绑同一端口，内核按四元组分流）。否则就是两个引擎抢一个端口。</li>
	 * </ol>
	 * <b>为什么抽成纯函数</b>：这样"同端口 + reusePort 该放行 / 没 reusePort 该拒绝"可以在
	 * <b>任何平台</b>上断言（包括 Windows），而不必先跑上 epoll —— 后者只有 Linux 才有。
	 *
	 * @throws IllegalStateException 任一条不满足（报错里带 {@code transportEngines[下标]}）
	 */
	static void checkPorts(List<EngineConfigYaml.TransportEngineConfigYaml> configured) {
		Map<Integer, Integer> indexByPort = new LinkedHashMap<Integer, Integer>();
		for (int i = 0; i < configured.size(); i++) {
			EngineConfigYaml.TransportEngineConfigYaml entry = configured.get(i);
			String where = "transportEngines[" + i + "]";
			Integer port = entry.getPort();
			if (port == null) {
				throw new IllegalStateException("<TransportManager> " + where + " 没有配 port：每个端点必须显式写端口"
						+ "（0 = 由 OS 分配临时端口）。不会替你回落到 tcpServerPort —— 两个端点抢同一个端口"
						+ "只会在 bind 时报 Address already in use，看不出是配置问题。");
			}
			if (port < 0) {
				throw new IllegalStateException("<TransportManager> " + where + " 的 port 不能为负数，实际=" + port);
			}
			if (port == 0) {
				continue;
			}
			Integer previousIndex = indexByPort.get(port);
			if (previousIndex == null) {
				indexByPort.put(port, i);
				continue;
			}
			if (declaresReusePort(configured.get(previousIndex)) && declaresReusePort(entry)) {
				continue;
			}
			throw new IllegalStateException("<TransportManager> " + where + " 与 transportEngines["
					+ previousIndex + "] 配了同一个端口 " + port
					+ "：一个端口只能绑一个引擎，请改成不同端口。"
					+ "（若确实要让多个端点同端口，相关端点都必须写 "
					+ "udp.reusePort: true / kcp.reusePort: true —— 那走的是 SO_REUSEPORT，"
					+ "只在 Linux/epoll 上有效。）");
		}
	}

	/**
	 * 该端点是否声明了 {@code SO_REUSEPORT}（{@code udp.reusePort} 或 {@code kcp.reusePort}）。
	 * <p>
	 * <b>只用于"同端口是否合法"这一条校验</b>：真正的"能不能开"由各引擎的
	 * {@code resolveReusePort} 判断（那里还要求 epoll）。
	 * <p>
	 * 注意这里按 {@code udp} / {@code kcp} 块判断，<b>不看端点类</b>：块的归属由下面
	 * "udp 块只对 UDP 端点有意义"那条校验保证 —— 一个 TCP 端点写了 {@code udp.reusePort}
	 * 会在那里失败，所以在这里被误认为"可 reusePort"不会带来错误放行。
	 */
	private static boolean declaresReusePort(EngineConfigYaml.TransportEngineConfigYaml entry) {
		if (entry.getUdp() != null && Boolean.TRUE.equals(entry.getUdp().getReusePort())) {
			return true;
		}
		return entry.getKcp() != null && Boolean.TRUE.equals(entry.getKcp().getReusePort());
	}

	/**
	 * 反射创建单个传输引擎。
	 * <p>
	 * 失败必须可见并带上定位信息：<b>是列表里的第几项</b> + 类名 + 期望的构造签名 + 根因。
	 * 静默回退到 TCP 会让"配置写错"表现成"跑起来是 TCP"，排查方向会被引到传输实现本身上；
	 * 而只报"构造签名不对"会掩盖真正的根因（例如 Netty 的 {@code 'session' is already in use}，
	 * 那是 AttributeKey 建了两次；又例如证书路径写错，那是 TLS 配置问题）。
	 */
	private static AbstractTransportEngine createTransportEngine(GameServerEngine server,
			Class<? extends AbstractTransportEngine> engineClass, TransportEndpoint endpoint) {
		try {
			return engineClass.getConstructor(GameServerEngine.class, TransportEndpoint.class)
					.newInstance(server, endpoint);
		} catch (ReflectiveOperationException e) {
			Throwable rootCause = e.getCause() != null ? e.getCause() : e;
			throw new IllegalStateException("<TransportManager> 创建传输引擎失败: " + endpoint.label() + " -> "
					+ engineClass.getName() + "（构造签名需为公开的 (" + GameServerEngine.class.getSimpleName()
					+ ", " + TransportEndpoint.class.getSimpleName() + " endpoint)）。根因: " + rootCause,
					rootCause);
		}
	}

	/**
	 * <b>配置差集</b>：{@code engine.yaml} 的 {@code tcpServerPort} 在本配置下<b>会不会被读到</b>。
	 *
	 * <p>
	 * <b>为什么需要它</b>（"配了但没人读"这一类的最后一处）：配了 {@code transportEngines} 之后，
	 * 每个端点的端口由 {@code transportEngines[].port} 决定，{@code tcpServerPort} <b>完全不被读</b>。
	 * 而它的名字看起来像"服务器的 TCP 端口"，于是最典型的误操作是
	 * <b>改它、然后重启、发现没生效</b> —— 那时排查方向会跑到防火墙/端口占用上。
	 * 基准工具的配置里还刻意把它写成"占位值"（与端点端口相同），更需要一句告警说明它不生效。
	 *
	 * <p>
	 * <b>为什么只告警不失败</b>：这个键在很多既有配置里都有（包括模板），
	 * 因为一个"不生效但无害"的键拒绝启动，会让升级变成一次事故。
	 * 判据：<b>会改变行为的东西失败，不会改变行为的东西告警</b> ——
	 * 与 {@code tls} 配在 UDP 端点上（会退回明文）必须失败形成对照。
	 *
	 * <p>
	 * <b>包内可见且是纯函数</b>：{@code TransportEngineSelectionTest} 直接断言返回值，
	 * 不必去抓日志（抓日志的用例在日志级别/异步 appender 一变就失效）。
	 *
	 * @param tcpServerPort 配置里的 {@code tcpServerPort}
	 * @param endpointCount 本次配置的端点数；{@code 0} 表示没配 {@code transportEngines}
	 *                      （那时这个键<b>就是</b>唯一端点的端口，不该告警）
	 * @return 需要告警时返回完整提示；不需要告警返回 {@code null}
	 */
	static String describeUnusedTcpServerPort(int tcpServerPort, int endpointCount) {
		if (endpointCount <= 0) {
			return null;
		}
		return "engine.yaml 的 tcpServerPort=" + tcpServerPort + " 在本配置下【不生效】："
				+ "已经配了 transportEngines（" + endpointCount + " 个端点），每个端点的端口由 "
				+ "transportEngines[].port 决定。改这个键不会改变任何监听端口 —— "
				+ "要改端口请改对应端点，或删掉 transportEngines 回到「单个 TCP 端点」的形态。";
	}

	/**
	 * 由配置里的类名解析传输引擎类型。
	 * <p>
	 * 判据与失败语义：<b>未配置</b>（{@code null} / 空白）→ 默认 {@link TCPNettyEngine}；
	 * <b>类不存在</b>或<b>不是传输引擎</b> → 抛 {@link IllegalStateException} 并在消息里带上类名。
	 * 不做"猜一个相似的类"或"回退 TCP"这类兜底 —— 那会把配置错误伪装成正常启动。
	 *
	 * @param className 配置里的全限定类名，可为 {@code null}
	 * @return 传输引擎类型（非 {@code null}）
	 */
	static Class<? extends AbstractTransportEngine> resolveTransportEngineClass(String className) {
		if (className == null || className.trim().isEmpty()) {
			return TCPNettyEngine.class;
		}
		String trimmed = className.trim();
		Class<?> clazz;
		try {
			clazz = Class.forName(trimmed, true, TransportManager.class.getClassLoader());
		} catch (ClassNotFoundException e) {
			throw new IllegalStateException("<TransportManager> transportEngines 里配的 className 指向的类不存在: "
					+ trimmed + "（请检查配置里的全限定类名）", e);
		}
		if (!AbstractTransportEngine.class.isAssignableFrom(clazz)) {
			throw new IllegalStateException("<TransportManager> transportEngines 里配的 className 必须是 "
					+ AbstractTransportEngine.class.getName() + " 的子类，实际配置的是: " + trimmed);
		}
		@SuppressWarnings("unchecked")
		Class<? extends AbstractTransportEngine> typed = (Class<? extends AbstractTransportEngine>) clazz;
		return typed;
	}

    @Override
	protected void _beforeExecuteOnce() {
		List<AbstractTransportEngine> engines = createTransportEngines(server);
		this.transportEngines = engines;
		this.udpClaimRegistry = createUdpClaimRegistry(engines);
		wireClaimLiveness(this.udpClaimRegistry);
		this.kcpSessionKeyRegistry = createKcpSessionKeyRegistry(engines);
		// 逐个挂进子链：它们同属 TRANSPORT 阶段，同阶段按加入顺序稳定排序、回滚时逆序，
		// 所以"先起的后关"这条对多引擎同样成立（见 ListCommand#resolvedCommandOrder）。
		for (AbstractTransportEngine engine : engines) {
			addCommand(engine);
		}
	}

	/**
	 * 把"这条可靠会话还在不在"的判据交给认领凭证登记表。
	 *
	 * <p>
	 * <b>为什么在这里接线</b>：只有本类同时认识"有哪些引擎"（{@link #transportEngines}）与
	 * "怎么跨引擎查会话"（{@link #getSession}）—— 登记表本身不认识传输层（它是纯 token 表，
	 * 见 {@link UdpClaimRegistry#setReliableSessionLiveness}）。
	 *
	 * <p>
	 * <b>判据为什么用 {@code getSession(...) != null} 而不是"会话对象上的关闭标记"</b>：
	 * 会话表是"这条会话还能不能用"的<b>唯一</b>真相（{@code SessionManager.closeSession()}
	 * 里"置关闭标记"与"摘表"发生在同一次调用里，两者之间只有几条指令），
	 * 而绑定里存的是会话标识符 —— 用它查表顺带做了 {@code identifierEquals}
	 * （id <b>加</b>注册时间），于是"会话 id 被回收重用"不会被误判成"还活着"。
	 *
	 * <p>
	 * <b>不接线的后果</b>：凭证的"签发会话已关闭"这条检查静默消失（fail-open），
	 * 离线期间拿旧票仍能认领成功。所以它由 {@code UdpSessionBindingTest} 端到端守住。
	 */
	private void wireClaimLiveness(UdpClaimRegistry registry) {
		if (registry == null) {
			return;
		}
		registry.setReliableSessionLiveness(identifier -> getSession(identifier) != null);
	}

	/**
	 * 本引擎配了 <b>UDP 家族</b>端点（裸 UDP 或 KCP）才建凭证登记表；一个都没有时返回 {@code null}。
	 * <p>
	 * <b>为什么两者共用一张表</b>：裸 UDP 与 KCP 都是“没有自己的登录”的通道 —— 会话由
	 * 数据报凭空建立，身份必须来自可靠通道（TCP/WS）的登录。认领协议与凭证形状完全相同，
	 * 分成两张表只会让“同一个玩家在两条通道上各拿一张票”变成两套状态。
	 * <p>
	 * <b>为什么放在这里而不是 {@code GameServerEngine} 构造期</b>：端点列表（以及每个端点的
	 * {@code udp} / {@code kcp} 块）只有本类知道 —— {@link #createTransportEngines} 是唯一
	 * 解析它的地方，在别处再解析一遍就会有两份“哪些端点存在”的判断，而它们必然漂移。
	 * <p>
	 * <b>为什么 TTL 取所有端点的最小值</b>：凭证是<b>引擎级</b>的（业务调
	 * {@code completeLogin} 时还不知道客户端会连哪个端点），而未认领会话的窗口是
	 * <b>逐端点</b>的。取最小值是最严格的一侧 —— 判据是“凭证活得比未认领会话的窗口更久
	 * 没有意义”（那个会话早就被回收了）。
	 * <p>
	 * <b>包内可见</b>（不是 private）：{@code UdpClaimWiringTest} 直接调用它来验证
	 * “哪种配置会建出登记表、TTL 取到几” —— 与 {@link #createTransportEngines} 同一处置，
	 * 这样不必启动引擎（不绑端口、不起 Netty）就能测。
	 *
	 * @param engines 本次启动创建的引擎（顺序与配置一致）
	 * @return 登记表；没有 UDP 家族端点时 {@code null}
	 */
	static UdpClaimRegistry createUdpClaimRegistry(List<AbstractTransportEngine> engines) {
		int minClaimTimeoutMS = Integer.MAX_VALUE;
		boolean hasClaimEndpoint = false;
		for (AbstractTransportEngine engine : engines) {
			if (engine instanceof UdpNettyEngine) {
				hasClaimEndpoint = true;
				minClaimTimeoutMS = Math.min(minClaimTimeoutMS, ((UdpNettyEngine) engine).claimTimeoutMS());
			} else if (engine instanceof KcpNettyEngine) {
				// KCP 与裸 UDP 共用同一个认领凭证登记表：两者都是“没有自己的登录”的 UDP 家族通道。
				hasClaimEndpoint = true;
				minClaimTimeoutMS = Math.min(minClaimTimeoutMS, ((KcpNettyEngine) engine).claimTimeoutMS());
			}
		}
		if (hasClaimEndpoint && claimTimeoutIsBelowRecommendation(minClaimTimeoutMS)) {
			// 我不在这里失败：claimTimeoutMS 小只影响"弱网下的认领成功率"，不会让服务起不来。
			// 但必须说出来 —— 默认 5s 在 20% 丢包下实测会撞 6 次 EXPIRED（客户端重试预算 3×3s=9s > 5s TTL）。
			EngineLogger.defaultLog.warn(
					"<TransportManager> udp.claimTimeoutMS / kcp.claimTimeoutMS 当前最小值 {}ms，低于建议的 {}ms。"
							+ "判据：它必须大于客户端一轮认领的重试预算（常见 3 次 × 3s = 9s），否则高丢包时客户端"
							+ "会在凭证过期后才完成认领。实测（20% 丢包）：5s → 6 次 EXPIRED、1.44 轮；10s → 0 次、1.06 轮。"
							+ "公网/弱网部署建议配 10~30s（它同时是安全参数，够用即可，别默认拉到 30s）。",
					minClaimTimeoutMS, RECOMMENDED_MIN_CLAIM_TIMEOUT_MS);
		}
		return hasClaimEndpoint ? new UdpClaimRegistry(minClaimTimeoutMS) : null;
	}

	/**
	 * 认领窗口是否低于建议下限（纯函数，便于用例直接断言阈值语义）。
	 * <p>
	 * 判据来自实测而非凭猜测：{@code claimTimeoutMS} 必须大于"客户端一轮认领的重试预算"，
	 * 而压测端与常见客户端是 3 次 × 3s = 9s；5s 在 20% 丢包下会稳定撞 EXPIRED。
	 * 取 10s 作为下限（9s 预算 + 1s 余量）。
	 *
	 * @param claimTimeoutMS 端点配置的最小认领窗口（毫秒）
	 * @return true 表示低于 {@link #RECOMMENDED_MIN_CLAIM_TIMEOUT_MS}，应当告警
	 */
	static boolean claimTimeoutIsBelowRecommendation(int claimTimeoutMS) {
		return claimTimeoutMS < RECOMMENDED_MIN_CLAIM_TIMEOUT_MS;
	}

	/**
	 * 本引擎是否有 KCP 端点启用了<b>每会话密钥</b>；有就建登记表并注入到每个 KCP 端点。
	 *
	 * <p>
	 * <b>为什么是引擎级</b>：密钥在业务登录（{@code completeLogin}）时派生，那时还不知道客户端
	 * 会连哪个 KCP 端点 —— 所以一张表按 keyId 索引，所有 KCP 端点共用。
	 *
	 * <p>
	 * <b>为什么要把 PSK 收集起来</b>：每会话密钥 = HKDF(PSK, 登录凭证)。多个端点用不同 PSK 时，
	 * 同一条凭证会派生出<b>多把</b>密钥（每个 PSK 一把），客户端用它连的那个端点的 PSK 派生，
	 * 所以服务端必须把每把都登记上。
	 *
	 * <p>
	 * <b>包内可见</b>（不是 private）：用例直接调用它来验证“哪种配置会建出登记表、注入了哪些端点”。
	 *
	 * @param engines 本次启动创建的引擎
	 * @return 登记表；没有端点启用 {@code perSessionKeys} 时 {@code null}
	 */
	static KcpSessionKeyRegistry createKcpSessionKeyRegistry(List<AbstractTransportEngine> engines) {
		List<KcpAead> psks = new ArrayList<KcpAead>();
		boolean enabled = false;
		for (AbstractTransportEngine engine : engines) {
			if (engine instanceof KcpNettyEngine) {
				KcpNettyEngine kcp = (KcpNettyEngine) engine;
				if (kcp.parameters().perSessionKeys()) {
					enabled = true;
					psks.add(kcp.parameters().aead());
				}
			}
		}
		if (!enabled) {
			return null;
		}
		KcpSessionKeyRegistry registry = new KcpSessionKeyRegistry(psks);
		for (AbstractTransportEngine engine : engines) {
			if (engine instanceof KcpNettyEngine) {
				((KcpNettyEngine) engine).setSessionKeyRegistry(registry);
			}
		}
		return registry;
	}

	/**
	 * 每会话 KCP 密钥登记表；{@code null} = 没有端点启用 {@code perSessionKeys}。
	 * <p>
	 * {@code GameServerEngine.completeLogin} 用它把“登录凭证”换成“这条会话的密钥”。
	 *
	 * @return 登记表；未启用每会话密钥时 {@code null}
	 */
	public KcpSessionKeyRegistry getKcpSessionKeyRegistry() {
		return kcpSessionKeyRegistry;
	}

	/**
	 * UDP 家族会话认领凭证登记表；<b>{@code null} = 本引擎没有 UDP 家族端点</b>
	 * （{@code transport.yaml} 的 {@code transportEngines} 里既没有裸 UDP 端点、也没有 KCP 端点）。
	 * <p>
	 * {@code null} 不是错误：它是“这台服务器不提供 UDP 家族通道”，而
	 * {@code ServerContext.completeLogin} 据此决定"登录响应里不加凭证字段"。
	 *
	 * @return 登记表；没有 UDP 家族端点时 {@code null}
	 */
	public UdpClaimRegistry getUdpClaimRegistry() {
		return udpClaimRegistry;
	}

	/**
	 * 优雅停服的第一步：让所有端点停止接受新连接（P2-2，2026-12-07）。
	 * <p>
	 * <b>幂等</b>；<b>不关闭已建立的会话</b> —— 它们由随后的命令链回滚统一关闭，
	 * 在此之前要继续服务已在途的请求。
	 * <p>
	 * 单个端点失败不影响其余（记 WARN 后继续）：停服不能被一个端点卡住。
	 */
	public void stopAcceptingNewConnections() {
		for (AbstractTransportEngine engine : transportEngines) {
			try {
				engine.stopAcceptingNewConnections();
			} catch (Throwable t) {
				EngineLogger.shutdownLog.warn("<TransportManager> 停止接受新连接失败（继续处理其余端点）", t);
			}
		}
	}

	public void closeSessionAsyn(SessionIdentifier identifier, String reason, int delayMS) {
		AbstractTransportEngine owner = findOwner(identifier);
		if (owner == null) {
			// 会话已不在任何引擎里（正常竞态：远端已断开或已被关过）。
			// 与单个引擎时代的行为一致：那时也是 getSessionImpl 返回 null 后什么也不做。
			return;
		}
		owner.getSessionManager().closeSessionAsync(identifier, reason, delayMS);
	}

	@Override
	protected void _afterRollbackOnce() {
		// P1-4：清空归属索引。关闭路径会摘掉大部分条目，但回滚时被取消的调度任务里
		// 可能还有未处理的关闭任务（它们不会触发监听），这里清一次，避免留下陈旧条目。
		ownerBySessionId.clear();
	}

	/**
	 * 发响应：按"哪个引擎拥有这个会话"分组，每个引擎只序列化一次。
	 *
	 * <p>
	 * <b>为什么不简单地"每个引擎都发一遍"</b>：{@code Response.getData(收件人数)} 会按人数
	 * retain 引用计数（见其 javadoc），而每个引擎都会为整份名单分配缓冲并<b>重新序列化一次</b>，
	 * 非属主的引擎只是把那块缓冲释放掉。多出来的序列化在<b>每响应一次</b>的热路径上，
	 * 而分组的代价只是每引擎一次 {@code ConcurrentHashMap} 查表。
	 *
	 * <p>
	 * <b>没有属主的收件人</b>（会话已关闭 / 从未存在）会被跳过：与单个引擎时代一样什么都不发，
	 * 区别是连缓冲都不会分配。
	 *
	 * <p>
	 * <b>一个引擎都没有时</b>不是"什么都没发"这么简单 —— 要分两种情况（不在命令链上 → 抛；
	 * 链上但还没启动 → 告警），理由见方法体里的注释。
	 *
	 * <p>
	 * <b>快路径（P1-4，2026-12-07）</b>：单收件人（请求-响应的绝大多数）只查一次归属表；
	 * 单引擎部署（最常见形态）直接转发，不再分配"按引擎分组"的临时 {@code ArrayList}。
	 * 只有"多引擎 + 多收件人"才走分组，复杂度与改造前一致（引擎数通常是 2~4）。
	 * <p>
	 * <b>归属索引（P1-4，2026-12-07 补齐）</b>：{@link #findOwner} 先查
	 * {@code sessionIdKey → 引擎} 索引（命中后仍做一次值语义校验），
	 * 缺失/过期才回落到"遍历引擎"并修正索引。索引由传输引擎通过
	 * {@code SessionOwnershipListener} 维护（会话建立时写、关闭时按同一会话对象删）。
	 */
	public void sendResponse(Response response, SessionIdentifier... recipients) {
		if (recipients == null || recipients.length == 0) {
			return;
		}
		if (transportEngines.isEmpty()) {
			// "一个引擎都没有"是两种完全不同的情况，处置必须分开 —— 否则这颗地雷的表现是
			// "客户端什么都收不到"，与"处理器没回包"完全一样，排查方向全错（2026-10-14 实测踩到）：
			//   ① 本实例不在引擎的命令链上（server 持有的是另一个 TransportManager）—— 编程错误：
			//      向它发响应永远到不了对端。**抛**，把静默丢包变成一次可见的失败并指路。
			//   ② 就是链上那个实例、只是传输层还没启动（或启动失败）—— 合法的中间状态：
			//      端口没绑就没有请求，也就不该有响应。只告警，不抛（抛会让启动期/关服期的
			//      定时任务或观察者钩子把一次"没人收"升级成故障）。
			// 其他方法（getSession / closeSessionAsyn / 计数）不抛：它们的"空"是正常结果
			// （会话可能只是已关闭），只有 sendResponse 会真的丢数据。
			if (server.getTransportManager() != this) {
				throw new IllegalStateException("<TransportManager> 这个实例不在引擎的命令链上：向它发响应"
						+ "永远到不了对端（本次 " + recipients.length + " 个收件人被丢弃）。"
						+ "请用 engine.getTransportManager() 取得链上那个实例 —— 每个 GameServerEngine"
						+ "只持有自己那一个，传输层管理器不该由调用方 new。");
			}
			EngineLogger.defaultLog.warn("<TransportManager> 传输层还没有引擎，{} 个响应收件人被丢弃"
					+ "（sendResponse 在传输层启动前被调用？）", recipients.length);
			return;
		}
		// 【单收件人快路径】（P1-4，2026-12-07）：请求-响应占绝大多数流量，
		// 只查一次归属表、零临时集合。多收件人才需要按引擎分组。
		if (recipients.length == 1) {
			SessionIdentifier only = recipients[0];
			if (only == null) {
				return;
			}
			AbstractTransportEngine owner = findOwner(only);
			if (owner != null) {
				owner.sendResponse(response, only);
			}
			return;
		}
		// 【单引擎快路径】：最常见的部署形态（一个端点）。直接转发，省掉"按引擎分组"的临时 ArrayList；
		// null 收件人与"不属于本引擎的收件人"由 AbstractTransportEngine 各自过滤/释放，不会泄漏引用。
		if (transportEngines.size() == 1) {
			transportEngines.get(0).sendResponse(response, recipients);
			return;
		}
		for (AbstractTransportEngine engine : transportEngines) {
			List<SessionIdentifier> owned = null;
			for (SessionIdentifier recipient : recipients) {
				if (recipient != null && engine.getSessionManager().getSessionImpl(recipient) != null) {
					if (owned == null) {
						owned = new ArrayList<SessionIdentifier>(recipients.length);
					}
					owned.add(recipient);
				}
			}
			if (owned != null) {
				engine.sendResponse(response, owned.toArray(new SessionIdentifier[0]));
			}
		}
	}

	public void sendResponse(Response response, Collection<? extends SessionIdentifier> recipients) {
		sendResponse(response, recipients.toArray(new SessionIdentifier[0]));
	}

	public Session getSession(SessionIdentifier identifier) {
		AbstractTransportEngine owner = findOwner(identifier);
		return owner == null ? null : owner.getSessionManager().getSessionImpl(identifier);
	}

	/**
	 * 本次启动的传输引擎（只读视图，顺序与配置一致）。
	 *
	 * <p>
	 * <b>给谁用</b>：① 用例要读"每个引擎实际绑到了哪个端口"（{@link AbstractTransportEngine#getBoundPort()}，
	 * 配置里写 0 时只有它能回答）；② 排查"为什么某个协议连不上"时先看这里有没有那个引擎。
	 * 生产路径不靠它发响应 —— {@link #sendResponse} 自己会找属主。
	 *
	 * @return 不可修改的列表；未启动时为空列表
	 */
	public List<AbstractTransportEngine> getTransportEngines() {
		return Collections.unmodifiableList(transportEngines);
	}

	/**
	 * 会话归属的引擎（P1-4 全局索引，2026-12-07）。
	 * <p>
	 * <b>快路径</b>：先查 {@code sessionIdKey → Owner} 索引，命中后仍用
	 * {@code getSessionImpl(identifier)} 校验一次（值语义：id + 注册时间）——
	 * 这一步防的是"会话 id 被回收重用"和"索引与真表短暂不一致"。
	 * <p>
	 * <b>慢路径</b>：索引缺失/过期时线性扫一次并<b>修正索引</b>（自愈）。
	 * 慢路径只在"会话刚建立但索引还没写"或"刚关闭但索引还没摘"的窗口里发生，
	 * 正常热路径不会走到。
	 * <p>
	 * 索引由 {@code AbstractTransportEngine} 通过 {@code SessionOwnershipListener} 维护，
	 * 见 {@code SessionManager#setOwnershipListener}。
	 */
	private AbstractTransportEngine findOwner(SessionIdentifier identifier) {
		if (identifier == null) {
			return null;
		}
		int sessionIdKey = identifier.getSessionIdKey();
		Owner indexed = ownerBySessionId.get(sessionIdKey);
		if (indexed != null) {
			if (indexed.engine.getSessionManager().getSessionImpl(identifier) != null) {
				return indexed.engine;
			}
			// 过期（id 被回收重用 / 会话已关但索引还没摘）：清掉，避免下次再走错。
			ownerBySessionId.remove(sessionIdKey, indexed);
		}
		for (AbstractTransportEngine engine : transportEngines) {
			SessionImpl session = engine.getSessionManager().getSessionImpl(identifier);
			if (session != null) {
				ownerBySessionId.put(sessionIdKey, new Owner(engine, session));
				return engine;
			}
		}
		return null;
	}

	/**
	 * 记录"这个会话属于这个引擎"（由传输引擎通过 {@code SessionOwnershipListener} 调用）。
	 * <p>
	 * <b>包内可见</b>：只有 {@code AbstractTransportEngine} 该调它。
	 */
	void indexSession(AbstractTransportEngine engine, SessionImpl session) {
		ownerBySessionId.put(session.getSessionIdKey(), new Owner(engine, session));
	}

	/**
	 * 摘掉会话的归属索引（由传输引擎在会话关闭后调用）。
	 * <p>
	 * <b>必须比较"是不是同一个会话对象"</b>：session id 会被回收重用，若只按引擎做
	 * {@code remove(key, engine)}，旧会话关闭时会把<b>新会话</b>的索引删掉
	 * （结果只是退回慢路径，但会让热路径变慢，且掩盖"索引是对的"这个事实）。
	 * {@link Owner} 没有覆写 {@code equals}，所以这里的 {@code remove(key, owner)} 按<b>引用</b>比较。
	 */
	void unindexSession(SessionImpl session) {
		int sessionIdKey = session.getSessionIdKey();
		Owner indexed = ownerBySessionId.get(sessionIdKey);
		if (indexed != null && indexed.session == session) {
			ownerBySessionId.remove(sessionIdKey, indexed);
		}
	}

	/**
	 * 会话归属索引项：引擎 + <b>那个具体的会话对象</b>。
	 * <p>
	 * 不覆写 {@code equals}（保持引用相等）：{@code SessionImpl.equals} 只比较 session id，
	 * 用它做"同一会话"的判据会把"id 被重用后的新会话"误判成旧会话。
	 */
	private static final class Owner {
		private final AbstractTransportEngine engine;
		private final SessionImpl session;

		private Owner(AbstractTransportEngine engine, SessionImpl session) {
			this.engine = engine;
			this.session = session;
		}
	}

	/** 全部引擎的在线会话总数（两个协议各自的会话都算）。 */
	public int getRegisteredSessionCount() {
		int total = 0;
		for (AbstractTransportEngine engine : transportEngines) {
			total += engine.getSessionManager().getRegisteredSessionCount();
		}
		return total;
	}

	/** 全部引擎待关闭的会话总数。 */
	public int getCloseSessionCount() {
		int total = 0;
		for (AbstractTransportEngine engine : transportEngines) {
			total += engine.getSessionManager().getCloseSessionCount();
		}
		return total;
	}
}