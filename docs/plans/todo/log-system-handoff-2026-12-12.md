# 日志体系改造：交接说明（2026-12-12）

> **用途**：换 IDE 继续开发时的唯一入口。读完这一份就能知道「改了什么、为什么这么改、
> 怎么验证、还剩什么没做、哪些坑别再踩一次」。
> **状态**：日志分流 + 行格式改造 **已交付并验证通过**（22 条用例绿）。
> **不在本文范围**：`user/item`、`config` 刷新、`ops-toolkit` 启动器等改动虽在同一工作区，
> 属于别的批次（见 §8），本文不涉及。

---

## 1. 一句话结论

日志从「一个 `default` 通道 + 人读格式」改成 **「按来源分通道 + 按级别汇聚」的正交结构**，
行格式统一为 **标准 logfmt + 带时区偏移的完整时间戳**，监控大盘可直接切词聚合，不需要自定义正则。

---

## 2. 本轮改了什么（文件清单）

### 2.1 日志配置（决定落盘位置与行格式）

| 文件 | 改了什么 | 为什么 |
|---|---|---|
| `mainserver/src/main/resources/log4j2-prod.xml` | 新增 6 个 appender（`App` / `User` / `Behavior` / `Monitor` / `Error` / `Warn`）；行格式改 logfmt；新增 `MONITOR_PATTERN` | 线上/预发布用；来源通道与严重度通道分开落盘 |
| `mainserver/src/main/resources/log4j2.xml` | 时间戳 `HH:mm:ss.SSS` → `yyyy-MM-dd'T'HH:mm:ss.SSSXXX` | 本机开发也保留人读格式，但时间轴必须和线上对齐 |
| `engine-demo/src/main/resources/log4j2.xml` | 同上 | 单独起引擎进程时看到的日志也要能对齐 |
| `ops-toolkit/.../OwnEngineWorkDir.java` | 两份探针模板（`CONSOLE_LOG4J2_TEMPLATE` / `LOG4J2_TEMPLATE`）同样升级时间戳 | 探针日志要能和被测进程、线上大盘按时间对齐 |

### 2.2 日志门面（决定代码怎么写）

| 文件 | 改了什么 |
|---|---|
| `mainserver/.../log/MainLogger.java` | 新增 `userLog` / `behaviorLog` / `monitorLog`；注释重写为「两个维度」的完整说明 |

四个通道（名字是契约，改名等于没配）：

| 常量 | logger 名 | 承载什么 | 落盘 |
|---|---|---|---|
| `userLog` | `...gameserver.log.user` | 某个玩家发生了什么：登录/登出/建号/踢人/存档收尾 | `user.log` |
| `behaviorLog` | `...gameserver.log.behavior` | 埋点：留存/漏斗/在线时长这类要算的事件 | `behavior.log` |
| `monitorLog` | `...gameserver.log.monitor` | 周期指标：每 N 秒一条、严格单行 logfmt | `monitor.log` |
| `defaultLog` | `...gameserver.log.default` | 兜底：启动、配置、DB、跨服、管理命令 | `app.log` |

### 2.3 调用点迁移

- **用户相关日志**：`mainserver/.../user` 下 **21 个文件、52 处** 从 `defaultLog` 迁到 `userLog`。
- **placement 周期日志**：`PlacementRuntime` 从 `defaultLog` 迁到 `monitorLog`，
  并按「健康 INFO / 异常 WARN」分级。

### 2.4 报告格式（决定单行长什么样）

| 文件 | 改了什么 |
|---|---|
| `mainserver/.../zone/placement/PlacementReport.java` | 新增 `Sep` 记录类统一两种输出的分隔符；机器格式从 `key:value` 改为 logfmt；新增 `token()` 把值内空白压成 `_`；新增 `placement.detail` 字段 |
| `mainserver/.../zone/placement/PlacementRuntime.java` | 周期日志走 `monitorLog`；健康 INFO、异常 WARN |

### 2.5 守卫用例（防止静默漂移）

| 文件 | 守什么 |
|---|---|
| `mainserver/src/test/.../log/LogConfigChannelsTest.java` | 通道名与 `MainLogger` 常量一致、来源通道不回流根、严重度从所有来源汇聚、logfmt 格式、完整时间戳、**一个 appender 只挂一个过滤元素** |
| `mainserver/src/test/.../zone/placement/PlacementReportTest.java` | 单行、严格 logfmt（按空格切开每段都是 `key=value` 且值内无额外 `=`） |

---

## 3. 设计要点（改之前必须知道）

### 3.1 来源与严重度是两个正交维度

- **来源**回答「谁产生的」→ 决定写哪个文件。
- **严重度**回答「多急」→ 决定额外汇聚到哪。

所以 **错误/警告不做成独立 logger**，而是由 appender 按 level 过滤，从所有通道汇聚到
`error.log` / `warn.log`。反例：若做成 `.error` 日志器，用户登录失败就得在 `.user` 和 `.error`
之间二选一——选前者错误文件漏了它，选后者用户日志漏了它，两个都要就写两遍。

同一条 ERROR 同时出现在「来源文件」和 `error.log` 是**刻意的**：
`user.log` 回答「这个玩家经历了什么」（完整时间线），`error.log` 回答「今天出过哪些错」（汇总）。

### 3.2 行格式契约

```
ts=2026-12-12T01:33:58.392+08:00 level=ERROR thread=main logger=... msg=<Smoke> 用户事件失败 userId=10086
```

- **`%level` 不用 `%-5level`**：`%-5level` 会输出 `INFO `（补一个空格），按空格切词就切出空字段。
- **`%d{...SSSXXX}` 必须带 `XXX`**：没有时区偏移，多机房汇总既不能排序也不能和 UTC 大盘换算。
- **`msg` 永远在最后、不加引号**：消息里本来就有空格/等号，解析方取「第一个 `msg=` 之后的全部内容」即可。
- **监控通道不套 `msg=`**：消息本身已是 logfmt，套一层会变成 `msg=placement.source=...`，值里出现第二个 `=` 就无法切词。
- **值里不允许空格与 `=`**：多值字段用 `:` 与 `,` 在值内部编码（`placement.detail=71:DRAINING:2,72:...`）。

### 3.3 placement 单行指标的字段

`placement.source` / `version` / `loadedAtMs` / `ageMs` / `localNodeId` / `unitCount` /
`states`（`ACTIVE:12,DRAINING:1,...`）/ `lastError` / 各项统计 / `placement.abnormal` /
`placement.detail`（仅非 ACTIVE 单元）。

读法：`ageMs` 持续增大 = 刷新停了；`deniedNotOwner > 0` = 路由指向已失权节点，先查归属不要调容量；
`routedToStaticFallback > 0` = 有单元没有归属快照，走了旧口径。

---

## 4. 怎么验证（照抄即可）

```powershell
# 编译 + 跑日志/placement 相关用例
mvn -o -pl mainserver -am test "-Dtest=LogConfigChannelsTest,PlacementReportTest,PlacementRuntimeTest,EnvLogLevelBridgeTest" "-Dsurefire.failIfNoSpecifiedTests=false"
```

**当前结果**（2026-12-12 实测）：

```
EnvLogLevelBridgeTest      5/5
LogConfigChannelsTest      6/6
PlacementReportTest        4/4
PlacementRuntimeTest       7/7
合计 22 通过，BUILD SUCCESS
```

**想看真实落盘形状**：临时写一个用例设 `-Dlog4j.configurationFile=classpath:log4j2-prod.xml`
和 `-Dgame.log.home=target/smoke-logs`，各通道打一行 INFO/WARN/ERROR，再读文件断言。
本轮验证时用的就是这个办法，确认了下面这四条同时成立（已验证后已删除该临时用例）：

```
monitor.log  ts=...+08:00 level=INFO thread=main placement.source=test placement.abnormal=0
user.log     ts=...+08:00 level=INFO  thread=main logger=...log.user msg=<Smoke> 用户事件 userId=10086
error.log    ts=...+08:00 level=ERROR thread=main logger=...log.user msg=<Smoke> 用户事件失败 userId=10086
warn.log     ts=...+08:00 level=WARN  thread=main logger=...log.user msg=<Smoke> 用户事件告警 userId=10086
```

---

## 5. 踩过的坑（**最重要的一节，别再踩一次**）

### 5.1 一个 appender 只能挂一个过滤元素

原来 `Warn` 用两个 `ThresholdFilter` 串联（先 DENY ERROR、再 ACCEPT WARN）。log4j2 **2.26.1** 直接报：

```
main ERROR appender RollingFile has no parameter that matches element ThresholdFilter
```

而且不是「忽略第二个」，是 **两个过滤一起丢掉** —— 实测 `warn.log` 里出现了 INFO 行。
正确写法是单条 `LevelRangeFilter minLevel="WARN" maxLevel="WARN"`。
已由 `severityAppendersUseSingleExactFilter` 守住（断言每个严重度 appender 只挂一个过滤元素并核对上下界）。

### 5.2 `monitor` 通道的 ERROR 进不了 `error.log`

`monitor` logger 是 `additivity=false`，不会回流到根。最初只挂了 `Monitor` + `Warn`，
于是 `.monitor` 上打的 ERROR 在 `error.log` 里永远看不到 —— 与「错误从所有通道汇聚」的约定直接矛盾。
已补 `Error` 引用，测试里 `aggregatesError` 从 `false` 改成 `true`。

### 5.3 配置文本改对了 ≠ 行为对了

上面两个坑都属于「配置写错但不报编译错、不报运行错，只是静默写错文件」。
**结论：改 `log4j2-*.xml` 之后必须真跑一次落盘验证**，只读 XML 的断言挡不住这类问题
（`LogConfigChannelsTest` 守的是「写了什么」，不是「解析成什么」）。

### 5.4 log4j2 `<Property>` 的值是元素文本

`<Property name="LOG_PATTERN">ts=...</Property>` 的值在**元素文本**里，不在 `value` 属性里。
用 DOM 解析时取 `getTextContent()`，取 `getAttribute("value")` 会得到空串（本轮真踩到过）。

---

## 6. 已知代价 / 需要知情的事

- **`%n` 在 Windows 上是 CRLF**，Linux 线上是 LF。采集端按行读时 strip 掉 `\r` 即可，不影响 logfmt 切词。
- **`Monitor` 通道的 rollover 与其它通道不同**：50 MB / 保留 14 个（指标量大且旧值参考价值低）；
  `Error` 保留 60 个（错误要留更久）。改之前想清楚，这不是笔误。
- **`SqlRoute` logger 保持 INFO**：逐条 SQL 的目标只在排障时看，本地/生产都不开 DEBUG。

---

## 7. 剩余未完成事项（按优先级）

### 7.1 重构 `AvoidMultipleStartup`（**2026-12-12 已完成**）

> **续作结果**：`.engine.lock` 与旧 `AvoidMultipleStartup` 已删除；GUARD 阶段改为
> `RuntimeStatusFileCommand`，只自动创建工作区目录并写 `pid.txt` / `port.txt`，不再做实例互斥。
> 同一实例仍由 `StartAttemptGate` 限制为只能尝试启动一次，端口冲突由传输层真实 `bind()` 报告。
> 同目录多实例会覆盖固定名称的状态文件，这两个文件不是实例注册表。
> 引擎侧 49 条相关用例、mainserver 的 `ServerLauncherEngineConfigTest` +
> `EngineLifecycleBridgeTest` 共 11 条通过，`mainserver` 433 个主源文件与 `ops-toolkit` 主源码编译通过。
> **端到端验证（2026-12-12 21:35）**：`ServerLauncherProbe` 返回 **`LAUNCHER_OK`**，
> `LAUNCHER_LOGIN resultConst=1 userId=180001001`、管理命令 / placement / reload / kick / shutdown
> 均成功，`PORT_CLOSED true`、`INFRA_INIT_COMPLETED 1`、`INFRA_DESTROY_COMPLETED 1`；
> 临时工作区写出 `port.txt=60431`、`pid.txt`，且没有 `.engine.lock`。
> 本次未提供 `--handshake-ds`，配置握手用例按设计跳过；跨进程踢人参数也未启用。
> 为跑真实登录，临时配置副本打开了 `EnableBackdoor`，并向本地 `user_z18` 补建了幂等的
> `db/schema/90-external/user.schema.sql` 登录表（只建表，未删数据、未改仓库配置）。
> 日志中仍有与本任务无关的 `userlog` 区段及 `ZoneManager` NPE，未在本轮处理。
> 以下保留改造前的分析，作为历史背景。

原位置：`engine/src/main/java/com/zyd/game/engine/core/AvoidMultipleStartup.java`（已删除）

改造前现状：判据是**工作区目录下的 `.engine.lock` 排他文件锁**（2026-12-04 从「端口探测」改过来的）。
用户的原话是「同一个 JVM 内、同一个引擎对象不能被 start 两次是合理的，但是不应该以所谓的工作区目录来做区分」。

**两个诉求被同一个锁语义混在了一起**：

1. 「同一 JVM 内同一引擎对象不能 start 两次」—— 这是**进程内**的对象生命周期问题，
   用静态标志位/对象状态就能表达，根本不需要文件锁；
2. 「同一个端口不能被两个进程同时监听」—— 这是**跨进程**的资源独占问题，
   而且 `TransportManager` 在 bind 时已经会点名报错。

文件锁恰好落在两者之间：它挡的是「同一工作区」，而工作区与「引擎对象」「端口」都**没有必然关系** ——
同一目录下换端口跑第二个实例会被误挡；两个不同目录抢同一个端口反而挡不住。
这就是「感觉不像正常项目」的根源。

**改造方向（待确认后再动）**：拆成两件事 —— 进程内重复 start 用对象状态判断；
端口独占交给 bind 失败（或对端口做一次真实 bind 探测）。工作区目录只用来放 `pid.txt` / `port.txt` 这类**状态文件**，
不再承担「互斥」职责。改动会触及 `UserExtension` / 各业务 Extension / `ops-toolkit` 探针，需要重跑
`ServerLauncherProbe` → `LAUNCHER_OK`。

### 7.2 `behaviorLog` 通道还没有真实写入点

已确认：全仓 `behaviorLog` 只有 3 处命中 —— 声明、注释、以及测试里的断言。**没有业务代码在写**。

需要先定规范再写代码：现有登录/登出埋点走 `user.record` 的 `DbAsynWriter` **落库**，不经本通道；
只有「库外还需要按行检索」的事件才写 `behavior.log`，否则同一件事会有两份记录。
**在规范定下来之前不要往里加日志**。

### 7.3 文档登记

本文尚未登记进 `archive/history/plan-status.md` 的表格。如果希望它被当成长期参考文档维护，需要加一行。

---

## 8. 工作区里不属于本轮的改动（**提交前必须分清**）

`git status` 里同时存在下列与本轮日志改造无关的改动，别一起提交、也别误以为是本轮引入的：

- `mainserver/.../user/item/UserItemExchangeService.java`（新文件）、`ItemExchangeResult.java`、`UserItemExchangeServiceTest.java`
- `mainserver/.../config/ReloadFailureReporter.java`（新文件）+ `ReloadFailureReporterTest.java`、`ConfigCacheInitial`、`ConfigCaches`、`ConfigSnapshotSources`
- `misc/.../item/ItemChangeReason.java`
- `ops-toolkit/.../OpenServerMain.java`（新文件）、`ops-toolkit/pom.xml`、`scripts/init-local-db.ps1`
- `docker-compose.yml`、`.gitignore`、`mainserver/docs/own-engine-deployment.md`、`docs/` 下若干篇
- 未跟踪目录 `config-cache/`、`mainserver/config-cache/`（本地运行产物，确认是否该进 `.gitignore`）

---

## 9. 下一步建议顺序

1. 先跑 §4 的命令确认 22 条用例仍绿（换 IDE 后环境可能有差异）。
2. ~~做 §7.1 的 `AvoidMultipleStartup` 重构~~（已于 2026-12-12 完成，含 `ServerLauncherProbe → LAUNCHER_OK` 端到端验证）。
3. 定 §7.2 的 `behaviorLog` 写入规范，再动代码。
4. 若需要长期维护本文，再登记进 `plan-status.md`。