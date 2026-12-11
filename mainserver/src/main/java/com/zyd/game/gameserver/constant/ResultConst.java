package com.zyd.game.gameserver.constant;


import com.zyd.game.protobuf.support.Message;

import java.util.HashMap;
import java.util.Map;

/**
 * <b>业务结果码</b>：{@code id} 就是线上协议里的 {@code resultConst}，改 id 等于改协议。
 *
 * <p><b>2026-12-07 重排</b>：删除了 61 个没有调用点的玩法结果码，保留的码改成连续区间
 * （{@code 1}、{@code 17–43}、{@code 2020–2037}）。新块只用此前从未分配过的 id 段，
 * 所以任何一个 id 都不会跨版本表示两种意思。<b>旧编号整体作废</b>，客户端必须同步；
 * 删除的 id 与含义见 {@code game-platform/mainserver/docs/result-codes.md} 的「已移除」表。
 *
 * <p><b>2026-11-16 起自包含，不再继承外部实现</b>。
 * 此前去不掉继承的唯一原因是外部任务框架把结果码写进了接口签名，
 * 而那条路径已随外部引擎一起删除，那 21 处编译错误随之消失。
 *
 * <p><b>保留了外部实现的哪几条语义</b>（改这里等于改排查口径，先读清楚）：
 * <ul>
 *   <li>类初始化时把带 {@code addToCache=true} 的常量登记进本类的表，<b>重复 id 当场抛</b>
 *       {@link IllegalArgumentException} —— 它挡的是「复制粘贴一个常量忘了改 id」，
 *       那种缺陷在线上表现为「两个业务错误码客户端分不出来」；</li>
 *   <li>{@link #SUCCESS} <b>不登记</b>（{@code addToCache=false}）：它是「没有错误」的哨兵，
 *       判定一律比 id，不需要按 id 反查实例；</li>
 *   <li>{@link #wrap(Integer)} 每次新建实例、不进表，所以 {@code wrap(1) != SUCCESS} ——
 *       比较结果码用 {@link #getId()} 或 {@link #isSuccess()}，不要用 {@code ==}。</li>
 * </ul>
 *
 * <p><b>并发</b>：{@link #CACHE} 只在类初始化（单线程）写入，之后只读，因此不需要同步容器。
 * 不要给它加运行期写入入口 —— 结果码集合是编译期常量，运行期新增意味着协议在变。
 */
public class ResultConst {
	/**
	 * 常量登记表：只用于类初始化期的重复 id 检测，运行期只读。
	 *
	 * <p><b>必须声明在所有常量之前</b>：静态初始化按源码顺序执行，放到常量下面会让常量初始化时
	 * 读到 {@code null}，表现为类初始化 {@code NullPointerException}（且栈里没有业务信息）。
	 */
	private static final Map<Integer, ResultConst> CACHE = new HashMap<Integer, ResultConst>();

	// 编号区间（2026-12-07 重排）：
	// [1]             成功（唯一；各版本含义不变）
	// [17, 1000)      通用 / 系统结果码（本类；2026-12-07 起为 17–43）
	// [2020, 3000)    登录 / 实名 / 会话（UserResultConst；2026-12-07 起为 2020–2037）
	// [3001, 100000)  未分配；玩法模块按 step=1000 申请
	// [600000, 700000] 保留给 MainServer
	//
	// 2026-12-07 删除了 61 个「有业务含义但没有任何调用点」的玩法结果码，并把保留的码
	// 连续化。新块只用此前从未分配过的 id 段（17–43、2020–2037），所以任何一个 id 都
	// 不会跨版本表示两种意思。旧编号整体作废（旧客户端/旧日志不能与新表混读）；
	// 删除的 id 与含义见 game-platform/mainserver/docs/result-codes.md 的「已移除」表。
	@ConstComment("成功")
	// 不登记进 CACHE：SUCCESS 是「没有错误」的哨兵，判定一律用 id 比较（见 isSuccess），
	// 不需要按 id 反查实例。
	public static final ResultConst SUCCESS = new ResultConst(1, false);
	@ConstComment("数量不足")
	public static final ResultConst NOT_ENOUGH = new ResultConst(17);
	@ConstComment("定义不存在")
	public static final ResultConst DEFINE_NOT_EXIST = new ResultConst(18);
	@ConstComment("定义不完整")
	public static final ResultConst DEFINE_INCOMPLETE = new ResultConst(19);
	@ConstComment("参数错误")
	public static final ResultConst PARAM_ERROR = new ResultConst(20);
	@ConstComment("用户不在线")
	public static final ResultConst OFF_LINE = new ResultConst(21);
	@ConstComment("不存在")
	public static final ResultConst USER_NOT_EXIST = new ResultConst(22);
	@ConstComment("不满足条件")
	public static final ResultConst NOT_SATISFY = new ResultConst(23);
	@ConstComment("未获得")
	public static final ResultConst NOT_GAIN = new ResultConst(24);
	@ConstComment("每日上限")
	public static final ResultConst DAILY_LIMIT = new ResultConst(25);
	@ConstComment("还有剩余次数")
	public static final ResultConst HAVE_REMAIN_TIME = new ResultConst(26);
	@ConstComment("过期")
	public static final ResultConst OUTDATED = new ResultConst(27);
	@ConstComment("不支持")
	public static final ResultConst UNSUPPORT = new ResultConst(28);
	@ConstComment("上限")
	public static final ResultConst LIMIT = new ResultConst(29);
	@ConstComment("次数达到限制")
	public static final ResultConst TIMES_LIMIT = new ResultConst(30);
	@ConstComment("已经存在")
	public static final ResultConst EXIST = new ResultConst(31);
	@ConstComment("CD中")
	public static final ResultConst NOT_COOL_DOWN = new ResultConst(32);
	@ConstComment("出现异常")
	public static final ResultConst EXCEPTION = new ResultConst(33);
	@ConstComment("状态有误")
	public static final ResultConst ILLEGAL_STATE = new ResultConst(34);
	@ConstComment("已经达到拥有上限")
	public static final ResultConst OWN_LIMIT = new ResultConst(35);
	@ConstComment("不支持该命令")
	public static final ResultConst ILLEGAL_CMD = new ResultConst(36);
	@ConstComment("错误")
	public static final ResultConst ERROR = new ResultConst(37);
	@ConstComment("服务暂不可用，请稍候重试")
	public static final ResultConst SERVICE_UNAVAILABLE = new ResultConst(38);
	@ConstComment("发生了不可预知的错误，请喝口水歇歇")
	public static final ResultConst UNKNOWN_ERROR = new ResultConst(39);
	@ConstComment("服不存在")
	public static final ResultConst ZONE_NOT_EXIST = new ResultConst(40);
	@ConstComment("重复设置")
	public static final ResultConst REPEATED_SET = new ResultConst(41);
	@ConstComment("开服时间不满足条件")
	public static final ResultConst ZONE_OPEN_DAYS_LIMIT = new ResultConst(42);
	@ConstComment("超时")
	public static final ResultConst TIME_OUT = new ResultConst(43);
	protected ResultConst(int id) {
		this(id, true);
	}

	protected ResultConst(int id, boolean addToCache) {
		this.id = id;
		if (addToCache) {
			addToCache(this);
		}
	}

	private static void addToCache(ResultConst resultConst) {
		ResultConst previous = CACHE.put(resultConst.id, resultConst);
		if (previous != null) {
			// 带上类名与 id：重复 id 是「复制粘贴忘改」，报错里没有 id 的话还得自己数一遍常量表。
			throw new IllegalArgumentException(String.format(
					"<ResultConst> Id(%d) repeated!, first:%s second:%s",
					resultConst.id, previous.getClass().getSimpleName(), resultConst.getClass().getSimpleName()));
		}
	}

	/** 结果码 id（线上协议字段 {@code resultConst}）。 */
	protected final int id;

	public int getId() {
		return id;
	}

	public boolean isSuccess() {
		return id == SUCCESS.id;
	}

	public boolean isUnsuccess() {
		return id != SUCCESS.id;
	}

	public boolean noSuccess() {
		return id != SUCCESS.id;
	}

	public Message putResultConstToMessage(Message message) {
		message.putInt("resultConst", getId());
		return message;
	}

	/**
	 * 按 id 还原一个结果码。<b>每次新建实例、不进缓存</b>，所以不要用它做 {@code ==} 比较。
	 *
	 * <p>用途是「把只有 int 的接口返回值转成本模块类型」（例如从配置或持久层读回来的结果码）。
	 * 要拿常量本身，直接用 {@code ResultConst.XXX} —— 常量是单例，可以 {@code ==}。
	 */
	public static ResultConst wrap(Integer id) {
		return new ResultConst(id, false);
	}

}
