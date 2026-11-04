package com.zyd.game.windowbench;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 指标的“词典”：每个指标的含义、怎么读、以及容易误读的地方。
 * <p>
 * 存在的理由：压测报告最容易被误用的方式不是算错，而是<b>读错</b> ——
 * 把端到端延迟当服务时长去换算窗口、把“已提交未完成”当并发数、在没到平台期时给推荐值。
 * 所以指标的解释不能只写在某次会话的口头说明里：报告本身要带上，
 * 这样任何人拿到 <code>report.html</code> 都能自己判断。
 * <p>
 * 单一来源：HTML 报告的列注解与“指标词典”章节都取自这里；
 * 新增指标时只改这一个地方（术语与 README §3 保持一致）。
 */
public final class MetricGlossary {

    /**
     * 一个指标条目。
     *
     * @param name      机器列名（与 TSV 表头一致，用于自动匹配）
     * @param title     中文名
     * @param meaning   它是什么（怎么测出来的）
     * @param howToRead 怎么用/怎么误读（这是最容易被忽略、也最值钱的一句）
     */
    public record Entry(String name, String title, String meaning, String howToRead) {
    }

    private static final List<Entry> ACTOR_ENTRIES = List.of(
            new Entry("window", "并发窗口",
                    "框架同一时刻允许执行的邮箱数（maxConcurrentTasks）。每个窗口都是独立 JVM 跑出来的。",
                    "窗口 < 可用 actor 数时结构上就压不满；此时吞吐偏低不代表能力。"),
            new Entry("cpu%", "进程 CPU 峰值",
                    "采样到的本进程 CPU 占用峰值百分比。",
                    "≥90% 时加窗口不会涨吞吐、只会抬高 P99；远低于 60% 而吞吐已平，说明瓶颈不在 CPU。"),
            new Entry("throughput", "吞吐",
                    "每秒完成的消息数（msg/s）。",
                    "要看平台期：曲线还在上升时，“最大窗口的吞吐”不是能力上限，而是测试范围不够。"),
            new Entry("svcP50us", "服务时长 P50（微秒）",
                    "消息体自身执行耗时（框架驱动消息体时才有）。",
                    "这是 Little's Law 的输入：窗口 ≈ 目标吞吐 × 服务时长。拿端到端延迟代替它会把排队时间算两遍。"),
            new Entry("svcP99us", "服务时长 P99（微秒）",
                    "同上，99 分位。",
                    "与服务时长 P50 一起看：P99 远大于 P50 说明有长尾（GC、锁竞争、下游抖动）。"),
            new Entry("queueP99ms", "排队 P99（毫秒）",
                    "提交 → 消息体开始执行之间的等待。",
                    "这是窗口够不够的直接证据：窗口偏小时它显著抬升，而服务时长不变。"),
            new Entry("e2eP50ms", "端到端 P50（毫秒）",
                    "提交 → 完成的耗时中位数（业务真正感知的延迟）。",
                    "含排队时间，所以不要拿它换算窗口。"),
            new Entry("e2eP99ms", "端到端 P99（毫秒）",
                    "同上，99 分位。",
                    "承不住时体验是“点不动”，所以端到端 P99 涨而吞吐不涨，就是过载信号。"),
            new Entry("peakRunning", "在管峰值",
                    "采样到的“同时有几个邮箱在执行”的峰值（下界）。",
                    "IO 阻塞型负载下它应等于窗口；内存型短消息下采样抓不到，接近 0 只说明负载本身并发深度不足。"),
            new Entry("rejected", "背压拒绝数",
                    "邮箱打满后提交被拒绝（或被丢弃）的次数。",
                    "正常水位必须是 0。>0 说明提交速率已超过消费能力，此时测的是“被拒绝的负载”。"),
            new Entry("profile", "档位",
                    "被测模块的 ActorRuntimeProfile（GLOBAL / SWORN …）。",
                    "不同档位窗口独立，数字不可混在一张表里比较。"),
            new Entry("adapter", "负载来源",
                    "内置模拟负载，或真实业务适配器类名。",
                    "模拟负载只反映框架与调度能力（自造 IO/CPU），不含真实下游；两者不可混比。"),
            new Entry("note", "备注",
                    "这一行来自哪个步骤（例如 run2-sweep）。",
                    "场景编排里用它对回场景中的哪一步。"),
            new Entry("completed", "完成消息数",
                    "本次实际完成的消息数。",
                    "小于 messages 时要看是否超时未跑完（报告会标注）。"),
            new Entry("messages", "消息总数",
                    "本次提交的消息条数（计划值）。",
                    "样本量太小时分位数不稳定，结论要谨慎。"),
            new Entry("actors", "actor 数",
                    "参与的 actor 个数。",
                    "必须 ≥ 目标窗口，否则窗口压不满。"),
            new Entry("timestamp", "运行时间",
                    "该行记录的写入时间。",
                    "同一次运行的行时间相同，跨运行对比才看它。"),
            new Entry("command", "命令 / 场景名",
                    "产生这一行的命令或场景（例如 sweep、scenario-xxx）。",
                    ""),

            // 舰队压测（模式 3）的表头 —— 列名与 FleetRun/CapacityReport 的表头一致
            new Entry("玩家数", "配置的玩家数",
                    "本轮尝试建立的虚拟玩家数。",
                    "承载量必须按“峰值在线”算，不是按这个数。"),
            new Entry("峰值在线", "峰值在线",
                    "本轮同时在线过的最多玩家数。",
                    "小于配置的玩家数时，这一轮证明的是峰值，不是配置值（压测端可能先到顶）。"),
            new Entry("单玩家/s", "单玩家吞吐",
                    "总吞吐 ÷ 玩家数。",
                    "它下滑说明单玩家体验已在退化 —— 即使总吞吐还在涨。"),
            new Entry("p50ms", "业务延迟 P50（毫秒）",
                    "业务请求（不含登录）的端到端延迟中位数。",
                    "登录单独统计：混进来会把最重的那次请求掺进分位数。"),
            new Entry("p95ms", "业务延迟 P95（毫秒）", "同上，95 分位。",
                    "看尾延迟的常用档位。"),
            new Entry("p99ms", "业务延迟 P99（毫秒）", "同上，99 分位。",
                    "桶上界与精确最大值取小，所以不会出现“P99 比最大还大”。"),
            new Entry("登录p95ms", "登录延迟 P95（毫秒）",
                    "登录请求的端到端延迟 95 分位（独立统计）。",
                    "登录往往是最重的一次请求（要下发初始化数据）；它变慢通常先于业务路径。"),
            new Entry("request数", "请求数",
                    "业务请求总数（不含登录）。",
                    "idle 脚本应为 0 —— 那是“纯连接承载量”的证据。"),
            new Entry("成功数", "成功数",
                    "收到成功响应的请求数（传输层成功；业务码另见“业务”列）。",
                    ""),
            new Entry("传输成功率", "传输成功率",
                    "收到成功响应的请求数 / 请求总数。",
                    "只说明网络与编解码没问题。业务被拒的请求也算在分子里，所以它可能很高而业务成功率很低 —— 别用它判断承载量。"),
            new Entry("业务成功率", "业务成功率",
                    "业务码被接受的请求数 / 请求总数（= 1 − 全部失败数 / 请求总数）。",
                    "判断“能不能承载”看这个。业务码被拒说明这一轮负载没成立（业务未开放、前置条件不满足），此时吞吐与延迟都没有意义。"),
            new Entry("超时", "超时数",
                    "请求在超时时间内没有响应。",
                    "分类统计：超时说明服务端处理不过来或 cmd 写错，与断连的处理方式不同。"),
            new Entry("断连", "断连数",
                    "连接被断开。",
                    "优先查服务端过载保护/踢人逻辑，而不是继续加窗口。"),
            new Entry("登录失败", "登录失败数",
                    "服务端明确拒绝登录（业务码非成功）。",
                    "先查 zoneId/账号/版本 —— 它的表现和“服务器扛不住”一模一样。"),
            new Entry("判定", "判定",
                    "clean / DEGRADED / DEGRADED(前提)。",
                    "clean=可用来说承载量；DEGRADED=服务端承不住；DEGRADED(前提)=这一轮没按配置跑起来，不是容量问题。"),
            new Entry("超时 / 断连", "超时 / 断连", "两类失败的次数。", ""),
            new Entry("协议错 / 业务", "协议错 / 业务", "协议解析失败数 / 业务码拒绝数。",
                    "业务拒绝不一定有问题（例如此业务未开放）；协议错一定是压测端或服务端编解码不一致。"),
            new Entry("吞吐/s", "吞吐（每秒）", "每秒完成的请求数。", "要与“单玩家/s”一起看。"),
            new Entry("实测边界", "实测边界", "扫描中最大的“干净”档位。", "干净=全部玩家登录成功且无超时/断连/协议错/掉队。"),
            new Entry("退化起点", "退化起点", "扫描中最小的“不干净”档位。", ""),
            new Entry("建议承载量", "建议承载量", "实测边界 × 安全系数（默认 0.7）。",
                    "打折是因为实测边界只代表“某一次、某个数据量、某个在线分布”。"),

            // 跨运行历史表（history.tsv / fleet-history.tsv / capacity-history.tsv）里的列
            new Entry("轮次", "配置名 / 运行戳", "产生这一行的配置名与 --run-tag（默认取运行时的时间戳）。",
                    "同一轮扫描的多个档位共用同一个轮次，用它把档位行归到同一次扫描。"),
            new Entry("目标", "目标地址", "这一轮连的 host:port。", "换服/换环境之后必须按它分组比较，不同服的数字不可混看。"),
            new Entry("脚本", "玩家脚本", "虚拟玩家执行的脚本名（idle / sworn-info / sworn-read …）。",
                    "脚本不同=负载不同：idle 量的是连接承载量，业务脚本量的是业务链路。"),
            new Entry("时长s", "稳态时长（秒）", "配置的稳态压测时长。",
                    "实际耗时与它不一致时（差得越多越糟），说明这一轮没跑到稳态，见结论里的前提提示。"),
            new Entry("档位数", "档位数", "本次扫描压了几个玩家数档位。",
                    "只有 1 档时给不出趋势，实测边界与退化起点会落空（报告会标注）。"),

            // advise 命令出的“模块额度建议”表
            new Entry("模块", "模块名", "actor 模块名（与 ModuleActorEntry 登记的一致，也是 actorId 的第一段）。",
                    "写错模块名的表现是“覆盖没生效、额度还是默认值”—— 参照启动日志里的 module permit ready 行核对。"),
            new Entry("目标QPS", "目标到达率 λ", "该模块每秒需要处理多少条消息（来自业务埋点/线上统计，不是压测端猜的）。",
                    "λ 是总额度需求的主因：它翻倍，所需额度基本也翻倍。"),
            new Entry("服务时长ms", "单条服务时长 S", "实测的单条消息服务时长（毫秒）—— Little's Law 的输入。",
                    "真实业务负载拿不到框架服务时长时，用“不限制档位的端到端 P50”近似（偏大 → 需求偏保守）。"),
            new Entry("并发需求", "平均并发需求", "λ × S：平均同时有几条消息在途（Little's Law 里的 L）。",
                    "所有模块的并发需求之和 才是“窗口够不够”的判据；它超过窗口就一定有人排队。"),
            new Entry("窗口余量", "窗口余量", "窗口 − 并发需求合计：还有多少个并发位置空闲。",
                    "余量是给突发用的（需求按平均算，峰值更高）：余量不足 20% 时突发会立刻表现为排队。"),
            new Entry("可持续总速率", "可持续总速率", "按当前加权平均服务时长，这个窗口最多能承受多少消息/秒。",
                    "λ 要涨时先看这个数：比反复跑扫描快得多（前提是 S 没变）。"),
            new Entry("理论额度", "理论额度", "由 Little's Law 推出的额度：λ × 单条服务时长 × (1 + 安全余量)。",
                    "真实业务负载的服务时长是用“不限制档位的端到端 P50”近似（偏大），所以这个值偏保守。"),
            new Entry("实测拐点", "实测拐点", "吞吐达到峰值 95% 的最小额度（再小就不够用）。",
                    "它只覆盖“压测当时那个到达率”：线上流量比压测高时，要以理论额度为准。"),
            new Entry("需求额度", "需求额度", "max(理论额度, 实测拐点)，并受单模块上限（= 窗口本身）截断。",
                    "这是“按流量应该给多少”；能不能给到还要看窗口装不装得下（见分配额度）。"
                            + "注意单模块能占满整窗，但同一窗口下 Σ(permit) ≤ 窗口，给满它就挤掉了同窗其它模块。"),
            new Entry("分配额度", "分配额度", "在目标窗口内实际能给的值：先保每个模块的最低可用额度，余量按需求比例分。",
                    "写进 actor_runtime.xml 的就是这个值。低于最低可用额度的会被标成“会排队”——那等于直接掉容量。"),
            new Entry("削减", "削减标记", "空 = 拿到全部需求；“已削余量” = 仍在最低可用额度之上，不会排队；“会排队” = 被削到拐点以下。",
                    "“已削余量”是安全的（流量涨过余量才开始排队）；“会排队”必须靠提高窗口解决，不能靠调额度。"),
            new Entry("保障", "保障优先级", "窗口不够时的排序：排队主导 = 优先保障；CPU 饱和 / 服务时长主导 = 可压缩。",
                    "它由负载性质推出，不是“哪个模块更重要”（那是业务判断，工具不替人做）。"),
            new Entry("负载性质", "负载性质", "这个模块靠什么吃资源：CPU 饱和 / 排队主导（IO 阻塞型）/ 服务时长主导。",
                    "CPU 饱和时加额度只会抬高 P99；排队主导时加额度有效 —— 这决定了“该不该给它更多资源”。"),
            new Entry("依据", "建议依据", "这一条建议是怎么算出来的（含 λ、S、余量与两个候选值的比较）。",
                    "评审时看这一列：数字对不对取决于 λ 与 S 这两个输入。")
    );

    /**
     * 同一指标在不同表里的不同列名 → 词典里的规范名。
     * <p>
     * 为什么需要别名：控制台表头为了对齐用缩写（{@code cpu%}），留底 TSV 用全名（{@code cpuPercent}），
     * 历史表还有中文列（{@code 请求数}）。它们指的是同一个指标。不映射的话，
     * HTML 报告里会出现“有的列有注解、有的没有”，看起来像忘写了。
     * <p>
     * <b>必须在 {@link #BY_NAME} 之前声明</b>：静态字段按声明顺序初始化，
     * {@code BY_NAME = index()} 里会读它 —— 反过来写就是“字段还没赋值就 index()”，
     * 现象是启动时的 {@code ExceptionInInitializerError: ALIASES is null}（实测踩过）。
     */
    private static final Map<String, String> ALIASES = Map.of(
            "cpuPercent", "cpu%",
            "请求数", "request数",
            "时间戳", "timestamp");

    private static final Map<String, Entry> BY_NAME = index();

    private MetricGlossary() {
    }

    private static Map<String, Entry> index() {
        Map<String, Entry> map = new LinkedHashMap<>();
        for (Entry entry : ACTOR_ENTRIES) {
            map.put(entry.name().toLowerCase(Locale.ROOT), entry);
        }
        for (Map.Entry<String, String> alias : ALIASES.entrySet()) {
            Entry entry = map.get(alias.getValue().toLowerCase(Locale.ROOT));
            if (entry == null) {
                // 别名指向不存在的规范名：那是词典自己写错了，不能静默（否则该列永远没有注解）。
                throw new IllegalStateException("MetricGlossary 别名 " + alias.getKey()
                        + " 指向不存在的指标 " + alias.getValue());
            }
            map.put(alias.getKey().toLowerCase(Locale.ROOT), entry);
        }
        return Map.copyOf(map);
    }

    /**
     * 按列名查（大小写不敏感，含 {@link #ALIASES} 里的别名）。找不到返回空 ——
     * 报告里会保留原列名但不加注解（新加的列还没写进词典时就是这个表现）。
     */
    public static Optional<Entry> find(String columnName) {
        if (columnName == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(BY_NAME.get(columnName.trim().toLowerCase(Locale.ROOT)));
    }

    /**
     * 自有引擎基准（{@code tools/RunOwnEngineBaseline}）的列。
     * <p>
     * 单独一组而不是混进上面那张表：那组是 Actor 窗口 / 舰队 / advise 的列，
     * 这一组只属于「自有引擎端到端基准」的两种负载模式（心跳 / 泳道）—— 两边的同名指标含义也不同
     * （例如这里的 throughput 是"一次请求-响应往返/秒"，不是业务消息/秒），混在一起会误导读报告的人。
     */
    private static final List<Entry> OWN_ENGINE_ENTRIES = List.of(
            new Entry("conns", "并发连接数", "本档位同时开出的连接数（每个连接一个线程，串行做一次往返）："
                    + "TCP 是一条 TCP 连接，UDP 是一个本地端口（= 引擎侧一个会话）。",
                    "它不是「玩家数」的同义词：这里每个连接只跑一种固定负载，不含登录与业务。"),
            new Entry("mode", "负载模式", "这行数字测的是哪种负载：pingpong = PING_PONG(3)/JSON（处理器不过泳道）；"
                    + "lane = CmdPbWithoutSeq(2)/真 protobuf（处理器过 actor 泳道）。",
                    "两种负载跑的是同一条链路（链路种类见 transport 列），差别在处理器那一层；"
                    + "跨运行汇总表里两种模式的行混在一起，没有这一列就会把「泳道的代价」读成「引擎变快了/变慢了」。"),
            new Entry("transport", "链路种类", "这行数字测的是哪种传输：tcp = 裸 TCP 长连接；"
                    + "udp = 裸 UDP（一条连接一个本地端口，一个数据报一条完整帧）。",
                    "两种链路的 errors 含义不同（TCP 是故障计数、UDP 是丢包计数），重传行为也不同"
                    + "（内核替 TCP 重传，UDP 不重传）。汇总表里两种链路的行混在一起，"
                    + "没有这一列就会把「链路的差别」读成「引擎变快了/变慢了」。"),
            new Entry("repeat", "第几次重复", "同一档位的第几次测量（1 起）。--repeat=1 时只有 1。",
                    "重复之间的极差就是这台机器的分辨率下限；差异小于它就不能当作「改动有效」。"),
            new Entry("roundTrips", "完成往返数", "测量窗口内成功收到响应的请求数（只统计响应通过语义断言的）。",
                    "与 errors 一起看：roundTrips 明显偏低而 errors>0，说明这一档已经不稳。"),
            new Entry("rttP50us", "往返延迟 P50（微秒）", "压测端发出到收到响应的单次往返延迟中位数。",
                    "这是「客户端看到」的延迟，含压测端自身调度与网络栈；同机压测时网络部分接近 0。"),
            new Entry("rttP90us", "往返延迟 P90（微秒）", "同上，90 分位。",
                    "与 P50 拉开很多时，先怀疑 CPU 已饱和，而不是先去调引擎参数。"),
            new Entry("rttP99us", "往返延迟 P99（微秒）", "同上，99 分位。",
                    "只报 P50 会掩盖尾延迟；判断「用户能不能接受」要看这一列。"),
            new Entry("rttMaxUs", "往返延迟最大值（微秒）", "测量窗口内最慢的一次往返。",
                    "偶发的极大值通常来自 GC 或线程调度；它出现而 P99 没动，说明不是容量问题。"),
            new Entry("errors", "失败数", "TCP：超时 / 断连 / 响应不符合预期（心跳回包里没有 serverTimestamp，"
                    + "或泳道回包的值不是 value+1）的次数；UDP：除上述之外，一次往返超时记一次"
                    + "（裸 UDP 无重传，超时后继续压 —— 所以 UDP 的这一列是【丢包计数】）。",
                    "errors>0 的档位其吞吐不可当作承载量：失败被算成「没完成」，吞吐被低估；"
                    + "首例原因在 note 列。TCP 与 UDP 的这一列不可直接对比（故障 vs 丢包）。"),
            new Entry("engineSessions", "引擎在册会话数", "测量结束时引擎会话表里的会话数（TransportManager.getRegisteredSessionCount()）。",
                    "交叉验证用：应约等于 conns（本基准不会主动断连）。"),
            new Entry("engineClosedSessions", "引擎已关闭会话数", "测量结束时引擎累计关闭的会话数（TransportManager.getCloseSessionCount()）。",
                    "应远小于 conns；异常增长说明服务端在主动断开（帧解析失败或空闲策略触发）。"),
            new Entry("laneRejected", "泳道被拒提交数（累计）", "actor 邮箱满导致提交被拒的次数"
                    + "（ActorRuntimeMonitor.snapshot() 各档位 rejectedSubmissions 之和）。",
                    "只在 mode=lane 时有意义（pingpong 不过泳道，恒为 0）。>0 说明有请求既不处理也不回包，"
                    + "此时该档位的吞吐与 errors 都要重新解释。"),
            new Entry("laneDenied", "模块额度被挡次数（累计）", "ms_session 模块拿不到并发额度被挡回去的次数"
                    + "（ModulePermitStats.deniedAcquires）。",
                    ">0 = 额度不够，该加大；恒为 0 且吞吐已到平台期 = 瓶颈不在这里（先看 CPU 与下游）。"
                    + "只在 mode=lane 时有意义。"));

    /**
     * 全部条目（HTML 的词典章节用）。
     */
    public static List<Entry> all() {
        java.util.ArrayList<Entry> all = new java.util.ArrayList<>(ACTOR_ENTRIES);
        all.addAll(OWN_ENGINE_ENTRIES);
        return all;
    }
}
