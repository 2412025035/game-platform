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
                    "被测类型的 ActorLane（CRITICAL / NORMAL / BEST_EFFORT；旧结果里的 GLOBAL/SWORN 分别对应 NORMAL/CRITICAL）。",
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
            new Entry("模块", "模块名", "actor 模块名（与 ActorTypeEntry 登记的一致，也是 actorId 的第一段）。",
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
     * 一个条目的英文版本（报告切到 English 时显示）。
     * <p>
     * 单独一张表而不是给 {@link Entry} 加三个字段：中文条目已经是报告与文档的单一来源，
     * 英文只是「同一份内容的另一种语言」。键是 {@link Entry#name()}，由
     * {@code MetricGlossaryTest} 守卫完整性（少一条就红，不会静默回退中文）。
     */
    public record En(String title, String meaning, String howToRead) {
    }

    private static final Map<String, En> ENGLISH = englishEntries();

    private static Map<String, En> englishEntries() {
        Map<String, En> map = new LinkedHashMap<>();
        en(map, "window", "Concurrency window",
                "Number of mailboxes the framework may execute at the same time (maxConcurrentTasks). Each window is measured in its own JVM.",
                "When the window is smaller than the number of available actors it cannot saturate by construction; low throughput then does not indicate capacity.");
        en(map, "cpu%", "Peak process CPU",
                "Sampled peak CPU percentage of this process.",
                "At 90% or more, more window will not raise throughput, only P99; well below 60% with flat throughput means the bottleneck is not CPU.");
        en(map, "throughput", "Throughput",
                "Messages completed per second (msg/s).",
                "Look for the plateau: while the curve is still rising, the largest-window throughput is not the capacity ceiling; it means the test range is too small.");
        en(map, "svcP50us", "Service time P50 (us)",
                "Time spent executing the message body itself (only when the framework drives the body).",
                "This is the input to Little's Law: window = target throughput x service time. Using end-to-end latency instead counts queueing twice.");
        en(map, "svcP99us", "Service time P99 (us)",
                "Same as above, 99th percentile.",
                "Read together with P50: a P99 far above P50 indicates a long tail (GC, lock contention, downstream jitter).");
        en(map, "queueP99ms", "Queueing P99 (ms)",
                "Wait between submission and the start of message-body execution.",
                "Direct evidence of whether the window is sufficient: it rises sharply when the window is too small while service time stays flat.");
        en(map, "e2eP50ms", "End-to-end P50 (ms)",
                "Median submission-to-completion latency (what the business actually observes).",
                "Includes queueing, so do not use it to size the window.");
        en(map, "e2eP99ms", "End-to-end P99 (ms)",
                "Same as above, 99th percentile.",
                "When overloaded, users perceive it as stuck; rising end-to-end P99 with flat throughput is an overload signal.");
        en(map, "peakRunning", "Peak in flight",
                "Sampled peak number of mailboxes executing simultaneously (a lower bound).",
                "For IO-blocking loads it should equal the window; for short in-memory messages sampling may miss it, and a value near 0 only means the load concurrency depth is too shallow.");
        en(map, "rejected", "Backpressure rejections",
                "Number of submissions rejected (or dropped) after the mailbox filled up.",
                "The normal level must be 0. Above 0 means the submission rate exceeds consumption, so what was measured is the rejected load.");
        en(map, "profile", "Profile",
                "ActorLane of the measured type (CRITICAL / NORMAL / BEST_EFFORT; legacy GLOBAL/SWORN map to NORMAL/CRITICAL).",
                "Windows differ per profile; numbers must not be compared in one table.");
        en(map, "adapter", "Load source",
                "Built-in simulated load, or the real business adapter class name.",
                "Simulated load reflects only the framework and scheduling (self-generated IO/CPU), not real downstream; the two are not comparable.");
        en(map, "note", "Note",
                "Which step this row came from (e.g. run2-sweep).",
                "Used in scenarios to map a row back to a step.");
        en(map, "completed", "Completed messages",
                "Messages actually completed in this run.",
                "If smaller than messages, check whether the run timed out (the report flags it).");
        en(map, "messages", "Total messages",
                "Messages submitted in this run (planned value).",
                "Percentiles are unstable with too small a sample; treat conclusions with care.");
        en(map, "actors", "Actor count",
                "Number of participating actors.",
                "Must be at least the target window, otherwise the window cannot be saturated.");
        en(map, "timestamp", "Run time",
                "Write time of this row.",
                "Rows of the same run share a timestamp; use it only for cross-run comparison.");
        en(map, "command", "Command / scenario",
                "Command or scenario that produced this row (e.g. sweep, scenario-xxx).",
                "");
        en(map, "玩家数", "Configured players",
                "Virtual players this round tried to establish.",
                "Capacity must be computed from peak online, not from this number.");
        en(map, "峰值在线", "Peak online",
                "Maximum number of players online at the same time in this round.",
                "When it is below the configured count, this round proves the peak, not the configured value (the load generator may have topped out first).");
        en(map, "单玩家/s", "Per-player throughput",
                "Total throughput divided by players.",
                "A decline means per-player experience is degrading even if total throughput still rises.");
        en(map, "p50ms", "Business latency P50 (ms)",
                "Median end-to-end latency of business requests (login excluded).",
                "Login is counted separately: mixing it in would pull the heaviest request into the percentile.");
        en(map, "p95ms", "Business latency P95 (ms)",
                "Same as above, 95th percentile.",
                "The usual tier for tail latency.");
        en(map, "p99ms", "Business latency P99 (ms)",
                "Same as above, 99th percentile.",
                "Takes the smaller of the bucket upper bound and the exact maximum, so P99 can never exceed the max.");
        en(map, "登录p95ms", "Login latency P95 (ms)",
                "95th percentile end-to-end latency of login requests (counted separately).",
                "Login is often the heaviest request (initial data push); it usually degrades before the business path.");
        en(map, "request数", "Requests",
                "Total business requests (login excluded).",
                "The idle script should report 0 - that is the evidence for pure connection capacity.");
        en(map, "成功数", "Successes",
                "Requests that received a successful response (transport level; business codes are in the business column).",
                "");
        en(map, "传输成功率", "Transport success rate",
                "Successful responses divided by total requests.",
                "Only says the network and codec are fine. Business-rejected requests still count in the numerator, so it can be high while business success is low; do not use it to judge capacity.");
        en(map, "业务成功率", "Business success rate",
                "Requests whose business code was accepted divided by total requests (= 1 - all failures / total requests).",
                "Use this to judge whether the system can carry the load. Business rejections mean the load did not take effect (feature disabled, preconditions unmet); throughput and latency are then meaningless.");
        en(map, "超时", "Timeouts",
                "Requests with no response within the timeout.",
                "Classified: a timeout means the server could not keep up or the cmd is wrong; handle it differently from disconnects.");
        en(map, "断连", "Disconnects",
                "Connections that were dropped.",
                "Check server-side overload protection / kick logic first rather than adding more window.");
        en(map, "登录失败", "Login failures",
                "Server explicitly rejected login (non-success business code).",
                "Check zoneId/account/version first - it looks exactly like the server cannot cope.");
        en(map, "判定", "Verdict",
                "clean / DEGRADED / DEGRADED(precondition).",
                "clean = usable for capacity; DEGRADED = server cannot cope; DEGRADED(precondition) = this round did not run as configured, not a capacity problem.");
        en(map, "超时 / 断连", "Timeouts / disconnects",
                "Counts of the two failure kinds.",
                "");
        en(map, "协议错 / 业务", "Protocol errors / business",
                "Protocol parse failures / business-code rejections.",
                "Business rejections are not necessarily a problem (e.g. feature disabled); protocol errors always mean the benchmark and server disagree on encoding.");
        en(map, "吞吐/s", "Throughput (per second)",
                "Requests completed per second.",
                "Read together with per-player throughput.");
        en(map, "实测边界", "Measured boundary",
                "Largest clean profile in the sweep.",
                "Clean = all players logged in and no timeout/disconnect/protocol error/straggler.");
        en(map, "退化起点", "Degradation point",
                "Smallest unclean profile in the sweep.",
                "");
        en(map, "建议承载量", "Recommended capacity",
                "Measured boundary x safety factor (0.7 by default).",
                "The discount exists because the measured boundary is one run, one data size, one online distribution.");
        en(map, "轮次", "Run tag",
                "Configuration name and --run-tag (defaults to the run timestamp).",
                "Profiles of the same sweep share a tag; use it to group rows into one sweep.");
        en(map, "目标", "Target",
                "host:port used in this round.",
                "After switching server/environment, group comparisons by it; numbers from different servers are not comparable.");
        en(map, "脚本", "Player script",
                "Script executed by virtual players (idle / sworn-info / sworn-read ...).",
                "Different script = different load: idle measures connection capacity, business scripts measure the business path.");
        en(map, "时长s", "Steady-state seconds",
                "Configured steady-state duration.",
                "When actual duration differs (the more, the worse) this round did not reach steady state; see the preconditions in the conclusion.");
        en(map, "档位数", "Profiles",
                "How many player-count profiles this sweep covered.",
                "A single profile gives no trend; measured boundary and degradation point will be empty (the report flags it).");
        en(map, "模块", "Module",
                "Actor module name (as registered in ActorTypeEntry, also the first segment of actorId).",
                "A wrong module name shows up as override did not take effect, permits stayed at defaults - check the module permit ready line in the startup log.");
        en(map, "目标QPS", "Target arrival rate lambda",
                "Messages per second this module must handle (from business metrics/online stats, not guessed by the benchmark).",
                "lambda is the main driver of total permit demand: double it and the required permits roughly double.");
        en(map, "服务时长ms", "Service time S (ms)",
                "Measured per-message service time (ms) - the input to Little's Law.",
                "When the framework service time is unavailable for real business load, approximate with the unlimited-profile end-to-end P50 (larger, hence conservative demand).");
        en(map, "并发需求", "Average concurrency demand",
                "lambda x S: average messages in flight (L in Little's Law).",
                "The sum over all modules is the criterion for whether the window is sufficient; above the window someone must queue.");
        en(map, "窗口余量", "Window headroom",
                "Window minus total concurrency demand: how many concurrency slots remain free.",
                "Headroom is for bursts (demand is an average, peaks are higher): below 20% bursts immediately show up as queueing.");
        en(map, "可持续总速率", "Sustainable total rate",
                "With the current weighted average service time, the maximum messages/s this window can sustain.",
                "When lambda is about to rise, look at this first: much faster than rerunning sweeps (provided S is unchanged).");
        en(map, "理论额度", "Theoretical permits",
                "Permits derived from Little's Law: lambda x service time x (1 + safety margin).",
                "For real business load the service time is approximated by the unlimited-profile end-to-end P50 (larger), so this value is conservative.");
        en(map, "实测拐点", "Measured knee",
                "Smallest permit count whose throughput reaches 95% of peak (less is insufficient).",
                "It only covers the arrival rate at benchmark time; when online traffic is higher, trust the theoretical permits.");
        en(map, "需求额度", "Required permits",
                "max(theoretical permits, measured knee), capped by the per-module limit (= the window itself).",
                "This is what the traffic deserves; whether it can be granted depends on the window (see allocated permits). A single module can consume the whole window, but the sum of permits must not exceed the window, so filling it squeezes other modules in the same window.");
        en(map, "分配额度", "Allocated permits",
                "What can actually be granted within the target window: each module's minimum usable permit first, then the remainder by demand ratio.",
                "This is what goes into actor_runtime.xml. Values below the minimum usable permit are marked will queue - that directly loses capacity.");
        en(map, "削减", "Reduction flag",
                "Empty = full demand granted; headroom reduced = still above the minimum usable permit, no queueing; will queue = cut below the knee.",
                "Headroom reduced is safe (queueing starts only after traffic exceeds headroom); will queue must be fixed by raising the window, not by tuning permits.");
        en(map, "保障", "Protection priority",
                "Ordering when the window is insufficient: queueing-dominated = protect first; CPU-saturated / service-time-dominated = compressible.",
                "Derived from load nature, not from which module is more important (that is a business decision the tool does not make).");
        en(map, "负载性质", "Load nature",
                "What this module consumes resources on: CPU saturated / queueing-dominated (IO-blocking) / service-time-dominated.",
                "CPU saturation means more permits only raise P99; queueing-dominated means more permits help - this decides whether to give it more resources.");
        en(map, "依据", "Rationale",
                "How this recommendation was computed (lambda, S, headroom and the comparison of the two candidates).",
                "Review this column: the numbers are only as good as lambda and S.");
        en(map, "conns", "Concurrent connections",
                "Connections opened simultaneously in this profile (one thread each, one round trip serially): TCP is one TCP connection, UDP is one local port (= one session on the engine side).",
                "It is not a synonym for players: each connection runs one fixed load, without login or business.");
        en(map, "mode", "Load mode",
                "Which load this row measures: pingpong = PING_PONG(3)/JSON (handler bypasses the lane); lane = CmdPbWithoutSeq(2)/real protobuf (handler goes through the actor lane).",
                "Both run the same transport (see the transport column); they differ at the handler layer. Mixed rows in the summary without this column would read the cost of the lane as the engine getting faster/slower.");
        en(map, "transport", "Transport",
                "Which transport this row measures: tcp = plain long-lived TCP; udp = plain UDP (one local port per connection, one datagram per full frame).",
                "The meaning of errors differs (TCP is fault count, UDP is packet-loss count) and so does retransmission (the kernel retransmits for TCP; UDP does not). Mixed rows without this column would read the difference between transports as the engine getting faster/slower.");
        en(map, "repeat", "Repeat index",
                "Which measurement of the same profile (1-based). With --repeat=1 there is only 1.",
                "The spread between repeats is this machine's resolution floor; a difference smaller than it cannot be called the change worked.");
        en(map, "roundTrips", "Completed round trips",
                "Requests that received a response within the measurement window (only responses passing the semantic assertion are counted).",
                "Read with errors: notably low roundTrips with errors above 0 means this profile is already unstable.");
        en(map, "rttP50us", "Round-trip latency P50 (us)",
                "Median single round trip from send to response, measured by the load generator.",
                "This is the client-observed latency, including the generator's own scheduling and the network stack; on the same machine the network part is near 0.");
        en(map, "rttP90us", "Round-trip latency P90 (us)",
                "Same as above, 90th percentile.",
                "When it is much higher than P50, suspect CPU saturation before tuning engine parameters.");
        en(map, "rttP99us", "Round-trip latency P99 (us)",
                "Same as above, 99th percentile.",
                "Reporting only P50 hides the tail; use this column to judge whether users find it acceptable.");
        en(map, "rttMaxUs", "Max round-trip latency (us)",
                "Slowest round trip within the measurement window.",
                "Occasional maxima usually come from GC or thread scheduling; if P99 did not move, it is not a capacity problem.");
        en(map, "errors", "Failures",
                "TCP: timeouts / disconnects / unexpected responses (heartbeat response without serverTimestamp, or lane response value not value+1); UDP: in addition, each timed-out round trip counts once (plain UDP has no retransmission and keeps going after a timeout, so this column is a packet-loss count for UDP).",
                "A profile with errors above 0 must not be used as capacity: failures are counted as not completed, so throughput is underestimated; the first cause is in the note column. The column is not comparable between TCP and UDP (faults vs. packet loss).");
        en(map, "engineSessions", "Registered engine sessions",
                "Sessions in the engine session table at the end of measurement (TransportManager.getRegisteredSessionCount()).",
                "For cross-checking: should be roughly equal to conns (this benchmark does not disconnect proactively).");
        en(map, "engineClosedSessions", "Closed engine sessions",
                "Cumulative sessions closed by the engine at the end of measurement (TransportManager.getCloseSessionCount()).",
                "Should be far below conns; abnormal growth means the server is closing connections (frame parse failures or idle policy).");
        en(map, "laneRejected", "Lane rejected submissions (cumulative)",
                "Submissions rejected because the actor mailbox was full (sum of rejectedSubmissions across profiles from ActorRuntimeMonitor.snapshot()).",
                "Only meaningful when mode=lane (pingpong bypasses the lane and is always 0). Above 0 means some requests are neither processed nor answered, so both throughput and errors for that profile need reinterpretation.");
        en(map, "laneDenied", "Module permit denials (cumulative)",
                "Times the ms_session module was turned away because it could not acquire a concurrency permit (ModulePermitStats.deniedAcquires).",
                "Above 0 = not enough permits, raise it; always 0 with throughput at plateau = the bottleneck is elsewhere (check CPU and downstream). Only meaningful when mode=lane.");
        return Map.copyOf(map);
    }

    private static void en(Map<String, En> map, String name, String title, String meaning, String howToRead) {
        map.put(name, new En(title, meaning, howToRead));
    }

    /**
     * 取某个指标的英文版本；没有登记时返回空串（报告会显示中文，不会抛异常）。
     * <p>
     * 完整性由 {@code MetricGlossaryTest} 守卫：{@link #all()} 的每个 name 都必须在这里出现。
     */
    public static En english(String name) {
        En en = ENGLISH.get(name);
        return en != null ? en : new En("", "", "");
    }

    /** 英文条目数（守卫用例用：必须等于 {@link #all()} 的大小）。 */
    public static int englishCount() {
        return ENGLISH.size();
    }

    /**
     * 全部条目（HTML 的词典章节用）。
     */
    public static List<Entry> all() {
        java.util.ArrayList<Entry> all = new java.util.ArrayList<>(ACTOR_ENTRIES);
        all.addAll(OWN_ENGINE_ENTRIES);
        return all;
    }
}
