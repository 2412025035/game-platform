# 最小运行闭环（T02）

> **2026-11-17 更新：本文提到的测试样例与探针已删除。**
> `DevMinimalServer` / `DevServerObserver` / `DevExtensionObserver` / `RunDevMinimalServer` /
> `DevMinimalServerTest` / `InfraStartupTest` 以及五个 `Xt*` 探针都随旧引擎路径退出。
> 当前验证走 `dev/ServerLauncherProbe`（生产入口，`LAUNCHER_OK`）、`OwnEngineLoginProbe`、
> `OwnEngineBootstrapProbe`。本文保留为当时的实测记录。

日期：2026-10-28
任务：`docs/plans/todo/platform-refactor-plan.md` §T02（在已选择的旧引擎方案上建立最小运行闭环）
基线：`archive/plans/done/baseline-2026-10-28-T00.md`、`archive/module-docs/mainserver/migration-behaviour.md`

这份文档回答两个问题：**本模块现在能启动到什么程度、怎么复现**；以及**启动链路上有哪些
外部引擎的硬约束**（不写下来，下一个人会再撞一次）。

## 一、结论（先看这段）

| 项 | 状态 | 证据 |
|---|---|---|
| 编译 | **通过** | `mvn -B -o -pl mainserver test` 退出码 0，编译 281 个源文件 |
| 单元测试 | **通过** | **32 个用例**（2 个需要外部依赖的集成用例默认跳过） |
| 启动（不连外部服务） | **通过** | `DevMinimalServerTest`：配置装载 → 监听 → ping/pong 往返 → 受控关闭 → 端口释放 |
| 启动（**真实 DB + Redis + RMI**） | **通过** | `InfraStartupTest`：`MyServerObserver` 拉起 9 段基础设施（工作区配置 → 库组/连接池 → Redis → 计数器 → 对象存储 → 调度 → 公共配置缓存 → 异步日志 → RMI）并按反序释放；6.4s |
| 启动（**全栈**：基础设施 + `MyRequestExecutor` + `UserExtension` + xt 协议） | **通过** | `FullStackStartupTest`：`<Extension> start init extension(name:UserExtension id:0)`、proto 描述符加载、xt 协议注册、监听可用，关闭时 `UserExtension` 反序销毁；6.6s |
| **登录（端到端，真实 DB + Redis）** | **通过（一次）** | `XtLoginProbe --zone=18`：xt 帧（cmd `0_0`）→ 分发 → `UserExtension.handleLoginTest` → 建号建用户 → 回包 `resultConst=1 resultMsg=success userId=17000000`（100 字节） |
| **断线 → 重连 → 注销保存（端到端）** | **通过** | `XtLifecycleProbe`：P1 登录成功 → P2 关连接 → P3 重登**同一 userId**（离线缓存复用）→ P4 关连接 → P5 回读 `UserOnlineRecord` 有当天记录（注销保存落库） |
| 端口被占用时启动失败 | **通过** | 同一用例第 1 段：`IllegalStateException`，且失败后端口可重新绑定 |
| **关服排空（业务侧刷完在线用户再停）** | **部分验证** | 协调器逻辑 6 条用例通过；端到端实测**没有命中**在线用户 —— 引擎的 `ListCommand` 按 `LifecycleStage` 逆序回滚，`UserExtension.destroy()`（会话关闭）先于 `MyServerObserver.onServerDestroy()` 执行，在线表已被清空，日志为 `关服排空: total=0`。判据：`P6_ONLINE_COUNT_AFTER_LOGIN=1` 而 `P7_ONLINE_COUNT_AFTER_SHUTDOWN=0`。**结论：drain 在真实关服路径里是兜底**（覆盖「关闭流程异常 / 会话未正常关闭」），不是主路径 |
| 基础认证/登录、用户/区服、注销保存、重连 | **已通过** | 见上两行端到端探针；MySQL `8.0.36` ✓、Redis 6 节点 `PONG` ✓、RMI 由 `kurmi` 本机自建 ✓ |
| **并发保存** | **未验证** | 无任何并发登录/保存压测；不要把单连接探针的结果当成并发可用 |
| 启动一半失败时的资源释放 | **部分验证** | 端口/事件循环可回收（用例第 1 段）；线程与连接池的完整回收**未逐一验证**（见 §四） |

**可以说的是**：「传输 + 协议 + 基础设施链（DB/Redis/RMI/调度/公共配置）+ 用户扩展与 xt 协议 + 登录 → 断线 → 重连 → 注销保存」已通过，关服排空的**代码路径**已接好但真实关服里是兜底；
**还不能**说的是「基础架构运行闭环全部通过」—— 仍缺**并发保存**的证据，以及关服排空在「会话未正常关闭」这条路径上的实测。

## 二、怎么复现

### 2.1 用例（推荐）

```powershell
$env:JAVA_HOME='C:\Users\dell\.jdks\ms-25.0.4.1'
$env:PATH="$env:JAVA_HOME\bin;$env:PATH"
Set-Location 'G:\c5001D_JDK21\game-platform'
mvn -B -o -pl mainserver test -Dtest=DevMinimalServerTest
```

日志：`platform-results/2026-10-28_T00-baseline/24-t02-mainserver-test-clean.log`
（273 个源文件真重编译 + 11 个用例；`23-…` 那次因为 `target/classes` 已被并发构建清空而走了增量路径，只用来看用例结果）。

### 2.2 独立进程

```powershell
Set-Location 'G:\c5001D_JDK21\game-platform'
mvn -B -o -pl mainserver dependency:build-classpath -Dmdep.outputFile=target\cp.txt
java -cp "mainserver\target\classes;$(Get-Content mainserver\target\cp.txt -Raw)" `
     com.zyd.game.gameserver.dev.RunDevMinimalServer --port=18080 --run-ms=5000
```

输出约定：先打印一条安全提示，再打印 `READY port=… configDir=…`，到时（或回车）后打印 `STOPPED`。
这两行直写 stdout 是有意的 —— 它们是进程间协议（脚本据此判断「能接请求」），不是日志漏改。

### 2.3 测试样例做了什么

- 生成 `msConfig.xml` / `msWorkspaceConfig.xml` / `log4j2.xml` / `ip_white.txt` / `ip_block.txt`
  到临时目录（`--config-dir` 可指定），并通过系统属性 `com.zyd.game.mainserver.configPath`
  与 `...workspaceConfigPath` 指给引擎；关闭时恢复原值，避免污染同一 JVM。
- 协议只配 **ping/pong（type=3）**，因此不需要 protobuf 描述符文件
  （xt 消息才会加载 `ProtoDescSetPath` / `ProtoMappingPath`）。
- 观察者用 `DevServerObserver` / `DevExtensionObserver`（只打日志，不初始化 DB/Redis/RMI/调度/用户）。

## 三、外部引擎的硬约束（本轮实测，都会影响后续设计）

1. **同一 JVM 只能启动一次**。`TCPNettyEngine` 构造时执行 `AttributeKey.newInstance("session")`，
   Netty 的 `AttributeKey` 名字在 JVM 内全局唯一，第二次构造抛
   `IllegalArgumentException: 'session' is already in use`。
   后果：**进程内重启不支持**（生产重启是换进程，不受影响；但任何「停掉再起」的测试/热重启都要另起 JVM）。
   用例因此把三段断言放在一个方法里，且顺序固定。
2. **TCP 监听地址写死 0.0.0.0**。`TCPNettyEngine._executeOnce()` 用
   `new InetSocketAddress(port)` 绑定，配置里的 `Host` 不参与；`IPWhiteFile` 只放宽「同 IP 连接数」，
   **不是访问控制**。后果：任何测试样例/冒烟进程都会对所有网卡可见，必须只在本机或隔离网络运行
   （`RunDevMinimalServer` 启动时打印醒目提示）。
3. **配置里必须有 `<ServerObserver>` 与 `<ExtensionFactory><ExtensionObserver>`**。
   前者缺失 → `ServerObserverManager` 直接 `ClassNotFoundException`；后者缺失 → `ExtensionFactoryConfig`
   解析时 NPE。也就是说「不需要扩展」也必须给一个观察者类名。
4. **启动失败时 `ServerObserverManager._rollbackOnce` 会 NPE**（观察者还没创建就回滚）。
   现象：日志里多一条 `<Command> rollback error`，其余命令的回滚照常执行（`Command.rollback`
   逐条 catch）。排查启动失败时不要把这条 NPE 当成根因。
5. **端口占用在传输层 `bind()` 时失败**（2026-12-12 更新；2026-10-29 的旧实现曾在
   `AvoidMultipleStartup` 阶段自行 bind 探测，后来改为工作区文件锁，如今工作区锁也已删除）。
   异常会指名具体端点、监听地址与排查命令；不要再按“GUARD 阶段端口探测”理解当前启动顺序。
6. **`com.sun.corba.se.impl.util.Version` 在 JDK 25 上不存在，但不影响启动**：
   `MonitorManager` 里的 `Version.VERSION` 是编译期常量，已被内联进字节码（实测 `Class.forName` 失败，
   但外部引擎实例能构造并完成 `MonitorManager` 初始化）。这条记录下来是为了避免下一个人
   看到 `javap` 里的引用就去补一个假的 JDK 内部类。
7. **关闭顺序按 `LifecycleStage` 逆序，扩展先于观察者销毁**。`ListCommand` 回滚时按 stage 逆序执行，
   所以 `EXTENSION`（`UserExtension.destroy` → 会话关闭 → 在线表清空）**早于** `OBSERVER`
   （`MyServerObserver.onServerDestroy` → 关服排空）。
   后果：**在观察者里做关服排空，正常路径下永远看到 `total=0`**（实测 `P6=1` / `P7=0`，
   服务端日志 `关服排空: total=0`）。要真正排空，只能在扩展销毁之前拦（例如扩展自己的 `destroy`
   里先排空再关会话），或者接受「drain 是兜底」这一定位。
   这条是**顺序事实**，不是配置问题；改顺序要动引擎的 stage 划分，属于 T05 范围。
8. **区服归属靠 `Host:TCPSeverPort` 与库里 `HostPort4MainServer` 逐字比较**。
   `MainServerGlobalZoneManageListener.checkZoneConfigList` 决定哪些区服属于本进程，
   端口改一位就对不上 → 一个区服都不属于本机 → 登录 `getZone` 返回 null → 回 `PARAM_ERROR(101)`。
   实测本机只有 zoneId 18/19（`zhb-1服`/`zhb-2服`），配置端口 60201。

## 四、未验证与阻塞（不要当成已完成）

| 项 | 现状 | 需要什么 |
|---|---|---|
| 登录 / 认证 / 会话身份 | **已验证**（单连接探针） | 见 §一 表格；多连接并发未验证 |
| 用户/区服数据、注销保存 | **已验证**（单连接探针） | 同上 |
| 断线重连 | **已验证**（单连接探针，离线缓存复用） | 并发重连、跨进程重连未验证 |
| 关服排空 | **部分验证** | 协调器逻辑 6 条用例通过；真实关服里 `total=0`（见 §三·7）。要验证兜底路径，需构造「会话未正常关闭」的场景 |
| **并发保存** | **未验证** | 无压测；需要多连接同时登录/注销的用例或探针 |
| 启动失败时的线程/连接池回收 | **部分验证** | 本轮只验证了「端口可重新绑定」；线程数、连接池、kumonitor 线程需要专门用例（建议在 T04 的并发收尾里一起做） |
| 真实配置与资源路径 | **未提供** | 生产 `./config/` 由部署方提供；本模块目前没有 `src/main/resources`（T07 要求显式化） |
| proto 代码生成链 | **缺失** | `proto.root` 指向原工程 `target/...-assembly`，`mvn clean` 会丢；登录消息类 `pjc5.cs.user.*` 在 game-platform 侧不存在（`pjc5-resources` 是空 jar），探针是手写 protobuf |

## 五、验证记录

| 步骤 | 命令 | 退出码 | 结果 | 日志 |
|---|---|---|---|---|
| 全量用例（含闭环用例） | `mvn -B -o -pl mainserver test` | 0 | 编译 273 个源文件；11 个用例全通过，其中 `DevMinimalServerTest` 用时 5.0s | `24-t02-mainserver-test-clean.log` |
| 敏感性①：删掉 ping 的 `ProtocolItemConfig` | 同上（javac + JUnitCore 独立跑） | 1 | 用例失败：`EOFException`（连接被关，收不到 pong） | `25-t02-sens1-no-ping-handler.log` |
| 敏感性②：把 `<ServerObserver>` 类名改错 | 同上 | 1 | 用例失败：`IllegalStateException: 混合服务器启动失败` | `26-t02-sens2-bad-observer.log` |
| 还原后重跑 | 同上 | 0 | `OK (1 test)` | `27-t02-sens-revert-ok.log` |

两次注入都是**可编译**改动（改配置模板字符串），还原后确认源码里没有残留注入内容。

## 六、改动文件（T02）

| 文件 | 改动 |
|---|---|
| `src/main/java/.../dev/DevServerObserver.java` | 新增：测试样例用观察者（只打日志） |
| `src/main/java/.../dev/DevExtensionObserver.java` | 新增：测试样例用扩展观察者（空实现） |
| `src/main/java/.../dev/DevMinimalServer.java` | 新增：生成最小配置 + 启动/关闭 + 端口探测 |
| `src/main/java/.../dev/RunDevMinimalServer.java` | 新增：独立进程入口（`--port` / `--run-ms`） |
| `src/test/java/.../dev/DevMinimalServerTest.java` | 新增：启动 → ping/pong → 关闭 → 端口释放 |
| `archive/module-docs/mainserver/external-dependencies.md` | 用例数与 T02 结论同步 |
