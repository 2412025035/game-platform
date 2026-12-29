# userjob → 自有引擎 actor lane：拆解与顺序

> **2026-11-16 更新：本文已成历史。** 外部引擎路径退出清单第 ③ 步已把 userjob 与 RMI
> 整块删除（`MyRequestExecutor` / `RegisterJobSessionManager` / 假人登录 / worker 服务 /
> `RMIProvider` …）。本文保留的是**当时的拆解与实测依据**，用来回答「为什么这么删」；
> 不要再按它去接 RPC04 —— 跨进程调用现在走 `server-rpc`（gRPC），登录只走引擎 lane。
> 进度与当前判据见 `own-engine-deployment.md` §6.4。

> 用户已拍板走 **B（迁到 lane，顺带退出 userjob）**。但实测后必须说明一件事：
> **这不是「一片」，是 4 片**，其中只有第 1 片能由 lane 直接替代，另外 3 片各自要找替代物。
> 一次全做等于把「引擎换了吗」和「userjob 退了吗」两个变量混在一起 —— 与当初选择分层迁移的理由相悖。

## 一、userjob 在本模块到底提供了什么（实测）

`grep` 全模块 266 个源文件，userjob 相关 import **21 个类型**，用法分 6 类：

| 类 | 提供什么 | 关键调用点 | lane 能直接替代？ |
|---|---|---|---|
| **A 会话任务串行化** | `postJob` / `createJob(canDrop)` / `cannotDrop` / `setWillRemoveAndSetTheLastJob` / `closeJobSession` | `MyRequestExecutor:220/226/244/249`、`AbstractRegisterJobSessionManager:264/265` | **能**（第 1 片） |
| **B 会话注册** | `registerUserJobSession(...)`、`RegisterJobSessionManager`、`BeforeRegisterValidateResult` | `UserHandler:82`、`AbstractLoginRegistrar`（整个类） | 部分（要重写注册链） |
| **C 机器位置** | `getUserJobClient().getMachineLocationInfo()` | `UserManager:65`（`takeOfflineUser` 用它判「同机复用 / 换机销毁」） | **不能**（第 2 片） |
| **D 假用户 / 本地消费** | `ILocalJobConsumerService`、`ILocalUserJobReceiveder`、`UserJobSenderService`、`UserJobReceivederService`、`UserJobManagementService`、`UserLocationHelper` | `UserService:342/371/382/406/417`、`DefaultLocalJobConsumeService:31` | **不能**（第 3 片） |
| **E 运维 / 监控** | `adjustWorkerSize`、`getWorkerLoadStatInfo`、`UserJobClientMonitorPoints` | `UserWorkerService:24-25`、`AdminHandler_AdjustRequestWorkerSize:24` | **不能**（第 4 片） |
| **F RMI 跨机注册** | `RMIRegisterFacade`、`DefaultUserJobClientRMIRegisterFacade` | 登录链 | **不能**（第 4 片） |

## 二、第 1 片：会话任务串行化（唯一能「换名即完成」的一层）

### 2.1 语义等价表

| userjob 的语义 | lane 上的对应 | 差异与处置 |
|---|---|---|
| 按会话串行 | `SessionRequestLane.submit(sessionIdKey, task)` / `submitDroppable(...)` | 键一致（都是 `sessionIdKey`）；lane 只有两条车道，没有「每会话任务上限」 |
| `canDrop=false` | `submit` | 直接对应 |
| `canDrop=true` | `submitDroppable` | 直接对应；但**满队列时丢不丢**由 lane 的队列策略决定，要确认与 userjob 的「每会话上限 100」是否等价 |
| `taskType` | `LogContext.wrap(task)` 折进日志上下文 | 纯日志字段，不需要 API |
| `setWillRemoveAndSetTheLastJob`（关服前把最后一个 job 跑完） | **无直接对应** | 要自己实现：标记会话「将移除」+ 保证已入队的任务不被丢弃。**这是第 1 片的主要工作量** |
| `closeJobSession`（会话关闭收尾） | `SessionCloseEvent` 已在 lane 上投递 | 收尾任务改成监听 `SessionCloseEvent` 即可 |

### 2.2 判据（用现成探针，不新写）

- `XtConcurrencyProbe`：8 连接并发登录 / 断线 / 复用登录 / 顶号 / 排空 —— 压的就是「按会话串行」；
- `XtLifecycleProbe`：登录 → 断线 → 重连 → 注销保存；
- **额外要造一个用例**：`setWillRemoveAndSetTheLastJob` 的语义（关服时已入队任务必须跑完）——
  现有探针只覆盖了「排空在线记录」，没覆盖「队列里还有任务」。

### 2.3 两套并存期间的危险

第 1 片做完、但第 2–4 片还没做时，userjob 仍然在（它还在做注册、机器位置、假用户）。
这时**同一个会话可能既被投递到 lane、又被投递到 userjob** —— 正是「两套队列都以为自己是串行的」。
做法：**第 1 片只换「投递目的地」，不删 userjob**；`MyRequestExecutor.addTask(Session, …)`
从 `postJob` 改成 `submit/submitDroppable`，并且**同一个任务只走一条路**（不要两边都投）。

### 2.4 「关服前把最后一个 job 跑完」这条语义的实测结论（2026-11-02）

调用链是 `IRequestExecutor.addSessionCommonEventTask`（**接口 default 方法**）→
`AbstractRegisterJobSessionManager.closeJobSession` → `MyRequestExecutor.setWillRemoveAndSetTheLastJob`。

**全仓 grep：`addSessionCommonEventTask` 只有 `MyRequestExecutor` 的一处 `@Override`，没有任何调用方**，
`closeJobSession` 也只有它自己那一处调用 —— 也就是说这条语义在本模块**从未接线**，
它不是「迁到 lane 时丢掉的功能」。

它由谁保证：自有引擎的 `SessionRequestLane` 按 `sessionIdKey` 严格 FIFO（`MAX_IN_FLIGHT 1` 实测），
邮箱用 `ActorLifecyclePreset.IDLE_30_MIN` —— **会话关闭不会立刻回收邮箱**，排队中的任务照常跑完；
真正的关服落库由 `UserDrainOnShutdown` 兜底（8/8 实测）。

处置：`closeJobSession` 在没有 userjob 的进程里抛带处置建议的 `IllegalStateException`
（而不是让 NPE 冒出来），守卫是 `CloseJobSessionGuardTest`。
**没有删它**：它是「会话关闭时刻的唯一业务钩子」的 userjob 版本，删掉再写回来要重走一遍讨论；
而且删了就没有地方记录这条语义该由谁保证。

## 三、第 2 片：机器位置（`OfflineUserCache` 依赖）

`UserManager:65` 用 `getUserJobClient().getMachineLocationInfo()` 判断「这个离线用户能不能在本机复用」。
它是**业务语义**：换机必须销毁对象（属性/连接属于旧机器）。

替代方案（按代价排序）：
1. **引擎侧提供**：自有引擎知道「本机标识」时，`ServerContext` 或配置里给一个 `machineLocation`；
2. **配置提供**：把机器位置写进 `engine.yaml` / workspace 配置，由部署方给；
3. **进程级常量**：`hostname:port` 组合 —— 与 userjob 现在的取值口径要核对是否等价。

**注意**：`mainserver/docs/lifecycle-and-concurrency.md` §五 早就记着「这一段未测」——
迁到 lane 时正好补上：`OfflineUserCacheTest` 已有 6 条覆盖判断逻辑，缺的是「机器位置从哪来」。

## 四、第 3 片：假用户与本地消费

`UserService.fakeUserLocallyLogin` / `fakeUserGlobalLogin` 造「假会话」把任务投给用户。
用途是「给不在本机的用户投递任务」与「本地消费别人的任务」——这是**分布式任务路由**，
不是引擎能力。替代方向：自有引擎的 actor 是**进程内**的，跨进程投递要另有一套（或随 T06 一起重做）。

**这条决定了 B 的上限**：只要还有跨进程任务投递，userjob 就不能整体退出。

## 五、第 4 片：运维与注册

- `adjustWorkerSize` / `getWorkerLoadStatInfo`：admin 命令「调请求 worker 数」——
  自有引擎的 worker 数是启动期配置（`RequestHandleWorkersNum` 那套），**没有运行时调整接口**；
  要么放弃这个命令，要么给引擎加能力（这属于「新增 API」，与能力归属表「0 项」的结论冲突，需要单独拍板）。
- `RMIRegisterFacade`：跨机注册，属分布式范畴（同第 3 片）。

### 5.1 第 4 片已落地的一半（2026-11-02）

`adjust_request_worker_size` **原先在自有引擎下会 NPE**（经 `UserWorkerService` → userjob 客户端，
而自有引擎没有那个客户端）。修法不是「给引擎加运行期调整接口」，而是**让命令说清真相**：

- `compat/AdminSupport` 新增 `adjustRequestWorkerCount(int)`，返回三态
  `SUCCESS / FAILED / UNSUPPORTED`（`EngineAdminSupport` 恒 `UNSUPPORTED`）；
- 处理器回 `EXECUTE_FAIL(17)` + 「worker 数是启动期配置，改它需要改配置并重启」；
- 判据：自有引擎 `--flow=admin` 探针里 `ADMIN_ADJUST resultCode=17` 且说明含「不支持」
  （`platform-results/2026-11-02_T05-E2/50-own-engine-admin-adjust/`）。

`getWorkerLoadStatInfo`（`print_info` 的 `jobWorkersLoad`）在自有引擎上返回 `n/a`，
同样是「显式说没有」而不是伪造 0。

**给引擎加运行期调整接口仍然是「新增 API」**，需要单独拍板 —— 本次没有做。

## 六、建议顺序与验收

| 片 | 内容 | 前提 | 验收 | 能否独立回滚 |
|---|---|---|---|---|
| **0** | 自有引擎接管传输（`engine-migration-step2.md` 第 2→3→6 步） | 无 | 全套探针 | 能（测试样例改回外部引擎实例） |
| **1** | 会话任务串行化换成 lane（含「最后一个 job」语义） | **第 0 片完成**（lane 要由引擎启动） | 并发探针 + 生命周期探针 + 新增的「关服时队列有任务」用例 | 能（改回 `postJob`） |
| 2 | 机器位置改由引擎/配置提供 | 无（可并行） | `OfflineUserCacheTest` 6 条 + 一次「换机不复用」的端到端 | 能 |
| 3 | 假用户/本地消费 | 先定「跨进程任务还要不要」 | 取决于结论 | 难 |
| 4 | 运维命令 + RMI 注册 | 取决于第 3 片 | 取决于结论 | 难 |

**已完成的部分（2026-11-02）**：

| 片 | 状态 | 证据 |
|---|---|---|
| 1 | **完成**：注册编排走 lane（`LocalRegisterDriver`）；「最后一个 job」经实测是**死代码**，该语义由 lane 的 FIFO + 邮箱保留 30 分钟满足（§2.4） | `platform-results/2026-10-30_T05-E/`、`platform-results/2026-11-02_T05-E2/` |
| 2 | **完成**：机器位置取本机 `Host:Port`（`javap` 证实与 userjob 的 `config.machineIdentifier` 逐字符相同） | `HostPortConfigTest` 3 条 + `OfflineUserCacheTest` 6 条 |
| 3 | **未做**：取决于「还要不要跨进程任务路由」 | — |
| 4 | **一半完成**：`adjust_request_worker_size` / `jobWorkersLoad` 在自有引擎上显式报「不支持」/`n/a`（§5.1）；RMI 注册属第 3 片 | `platform-results/2026-11-02_T05-E2/50-own-engine-admin-adjust/` |

**第 1 片不能先做**（这一点我一开始写错了，实测代码后纠正）：`SessionRequestLane` 由引擎的
`LifecycleStage.REQUEST_LANE` 阶段启动，**自有引擎没接管传输时 lane 根本没起来** ——
在外部引擎下把 `postJob` 改成 `submit` 会直接调到一个没启动的 actor runtime。
所以 B 的真实顺序是：**先让自有引擎跑起来（`engine-migration-step2.md` 的第 2→3→6 步），
再做第 1 片**。这也正是交接文件里那条「T05 先后顺序不能反」的同一个坑。

第 3、4 片实际上取决于一个更上游的问题：**这套系统还要不要跨进程任务路由？**
如果不要，userjob 才能真正退出；如果要，B 的目标应该是「会话任务走 lane、跨进程任务留在 userjob」，
而不是「整体退出」。

## 七、本文档的边界

- 只统计了 `com.legacy.game.pjc5.userjob*` 的 import 与直接调用；`pjc5.rmi.dto.userjobclient.*`
  （`SerializableSession` 等 DTO）另算，未纳入。
- 「lane 能直接替代」只核了**方法签名与键的口径**，没有核**队列策略差异**
  （userjob 每会话上限 100 / 会话上限 3000 / 48 worker rotation vs lane 的 actor 队列）——
  这一条要在第 1 片的回归里用并发探针观察，不要凭配置数字推断。
