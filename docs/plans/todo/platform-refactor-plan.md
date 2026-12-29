# game-platform 改造任务书

> **现行状态（2026-12-29 整理）**：🚧 长期主线进行中；仅剩 placement/排空边界、C02/S02 残留清理、T08（T07 已收口）。回归基线以 `docs/current/verification.md` 与 `archive/plans/plan-done.md` 为准，不再引用 2026-12-17 的 26 reactor / 4207 条旧基线。
> **历史记录**：原 §1–§2、§4 已完成任务细则（R00/T00–T07）、§5–§7 已迁至 `archive/module-docs/platform-refactor/plan-history-2026-10.md`；本文件保留模块边界（§3）、现行主线（§4.1）、T08（§4.2）与分卷索引。
> 原编写日期：2026-10-28；2026-12-29 按 LLM 优先整理（历史段归档，现行状态前置）。

## 1–2. 总体目标与 2026-10-30 事实核对（已归档）

> 原始目标、任务编号（T00–T08、C01/C02、S01/S02、M01/M02、W01–W03、RPC01–RPC05、DEP01–DEP03）与当时核对事实见 `archive/module-docs/platform-refactor/plan-history-2026-10.md` §1–§2；现行主线见 §4.1。

## 3. 目标模块边界

| 模块 | 应承担 | 不应承担 |
|---|---|---|
| `base-util` | 零第三方依赖的通用纯工具 | 用户、区服、DB/Redis、服务单例、全局业务配置 |
| `protobuf-support` | 描述符、映射、消息表示与协议工具 | 游戏服业务 DTO、协议资源的全仓猜测搜索 |
| `actor-virtual` / `actor-pool` | 调度、邮箱、额度、生命周期与观测 | 登录协议、用户数据库、区服路由；两个模块也不应相互依赖 |
| `engine-api` | 消费方确实需要的协议、会话、扩展与运行时契约 | 旧引擎大门面的镜像、Netty/数据库实现类型、无消费方的预留 API |
| `engine` | 传输、会话、协议分发、引擎生命周期与真实运行统计 | 游戏账号、DB/Redis/RMI 配置、玩法策略、全局业务单例 |
| `mainserver` | 游戏服组合根、用户/区服生命周期、用户库存所有者、持久化协调、服务适配 | GM 页面/权限与审批；其它角色直接改用户状态；给底层引擎反向提供业务类型 |
| `misc`（已有） | 公共领域模型、区服/战区快照；物品不可变值对象、定义和纯计算 | User/Session、可变用户库存、用户物品写服务与专用 DAO、角色单例、启动即连接基础设施 |
| `rpc-core`（已有） | gRPC 通道/服务与描述符等传输底座 | 物品、用户和 GM 业务字段与状态 |
| `server-rpc`（已有） | 内部有类型契约、编解码、调用适配；GM/跨服与用户所有者之间的查询和命令 | GM 页面、用户对象图、任意代码执行、复制一套用户库存状态 |
| `gm`（本次规划新增） | 独立管理应用：身份/权限、页面/API、节点与用户查询、审批、批次、操作审计 | 依赖 mainserver 的实现类/单例；直接写玩家物品库；复刻全部 admin 命令或提供任意 SQL/Shell 入口 |
| `engine-demo` | 可运行的独立引擎示例与最小协议测试样例 | 真实生产账号/私有配置依赖 |
| `windowbench` | 客户端、负载、测量、报告、离线留底 | 服务端业务状态的权威维护；把协议资源路径碰巧命中当正确加载 |

上表是目标边界，不宣称现有源码已经完全符合。`misc` 和 `server-rpc` 已存在；
`gm` 已是独立管理模块（表单登录+CSRF、审计/审计查询、用户/物品只读与预览发放已落地；权限范围细分、审批流、导出未做，现行状态见 `gm/docs/status-and-deploy.md`「当前状态」），
当前游戏进程内的 admin 通道仍是运行期管理入口，不等同于 GM 产品。
物品共享模型与纯计算在 `misc`，用户库存写侧在 `mainserver` 的 `user.item`（见 `archive/plans/done/generic-item-system-2026-11-24.md`）。

物品属于用户，不妨碍各角色共享物品定义；共享代码也不等于共享状态写入权。
不把一切用户相关 DTO 都搬进 mainserver，也不因为 GM 要显示背包就把库存写实现保留在 misc。
数据访问基础设施仍由 `data-support` 提供，业务仓储由状态所有者装配。
GM 的加入只增加一个部署模块，不提前拆出一串 api/impl/client/server artifact。

## 4. 任务依赖与执行顺序

### 4.1 当前主线（2026-12-29）

| 事项 | 状态 | 入口 |
|---|---|---|
| placement 缺失语义 / 排空在途写 | 🚧 待施工（T08 前必须关闭的正确性边界） | `docs/plans/todo/platform-refactor-continuation_plan.md` §1.3；`docs/current/active-work.md` |
| C02/S02 残留清理 | 🚧 未收尾（含 `MyByteBuffer`、`AdminHandler_CommandLine.MyWriter`、`UserPropKey` 旧玩法常量等，需按有数据依据的方式处理） | `docs/plans/todo/platform-refactor-continuation_plan.md` §1.1；`docs/plans/todo/platform-refactor-plan-09-cleanup.md` |
| T08 原生 Linux 容量与性能验证 | 未开始（前置：语义、资源所有权与发行形态稳定） | §4.2 |

已完成任务（R00、C01/S01/DEP01、M01/M02、W02/W03、T04–T07、RPC01–RPC05、DEP02 等）的详细记录与 2026-10-30/11 月进度表已归档至 `archive/module-docs/platform-refactor/plan-history-2026-10.md`；已收口专项见 `archive/plans/plan-done.md`。分卷中的完成记录见对应分卷归档文件。

### 4.2 T08：真实平台容量与性能验证

**前置**：语义与资源所有权稳定，启动/请求/关闭正确性已经通过。

工作：

- Windows 测 NIO 正确性；WSL 只验证 epoll/reusePort/GRO 等 Linux 能力正确性。
  不用 WSL 吞吐推断原生 Linux 性能，不重复实施已经落地的 Linux 能力。
- 原生 Linux 按相同 JDK、配置、协议、数据集、连接数、预热与稳态条件建立新基线。
- 分清 transport、Actor、DB/Redis/RMI 下游瓶颈；记录 offered/completed、
  错误、拒绝、队列、延迟、CPU、线程、堆/直接内存、GC 等有明确定义的指标。
- 容量配置根据观测决定，不用猜测值去修改生产配置。
- 每次执行归档命令与元信息、机器可读原始记录、完整报告、结论与局限；
  HTML 离线可读，不用 CDN。

**验收**：报告说明测试环境、稳定窗口、资源约束、误读边界与可复现命令。
性能门槛由首轮原生基线与业务目标共同确定，本任务书不虚构吞吐目标。

## 5–7. 协作规则、验证纪律与历史提示词（已归档）

> 原 §5 多模型协作与交付规则、§6 执行环境与验证纪律、§7 开场提示词（针对 R00 的历史模板）已迁至 `archive/module-docs/platform-refactor/plan-history-2026-10.md`。现行验证规则见 `docs/current/verification.md`；模块约定见各模块 `copilot-instructions.md`。

## 分卷索引（2026-12-11 拆分；2026-12-29 更新）

本文档按顶层章节拆分为多个文件，**章节编号保持不变**（引用「§10」「§13.4」时按编号对应到下表）。
主文件保留 §3 模块边界、§4 现行主线与 T08、分卷索引；§1–§2、§5–§7 已归档。

| 章节 | 文件 | 现行状态 |
|---|---|---|
| §8 Misc 与通用战区 | `docs/plans/todo/platform-refactor-plan-08-misc-warzone.md` | 设计现行；§8.6–§8.9 实施记录已归档至 `archive/module-docs/platform-refactor/08-misc-warzone-records-2026-11.md` |
| §9 旧内容清理与功能精简 | `docs/plans/todo/platform-refactor-plan-09-cleanup.md` | 现行；C02/S02 未收尾 |
| §10 服务器间通信（gRPC） | `docs/plans/todo/platform-refactor-plan-10-rpc.md` | 设计现行；RPC 实施记录/历史实验已归档至 `archive/module-docs/platform-refactor/10-rpc-history-2026-11.md` |
| §11 第三方依赖升级 | `docs/plans/todo/platform-refactor-plan-11-dependency-upgrade.md` | 治理原则现行；DEP 实验记录已归档至 `archive/module-docs/platform-refactor/11-dependency-upgrade-history-2026-11.md` |
| §12 条件触发的扩展路线 | `docs/plans/todo/platform-refactor-plan-12-extension-roadmap.md` | 条件触发参考（不占施工位） |
| §13 自有 GM 与物品系统 | `docs/plans/todo/platform-refactor-plan-13-gm-and-item.md` | 边界设计现行；§13.7 实施顺序记录已归档至 `archive/module-docs/platform-refactor/13-gm-item-history-2026-11.md` |

现行施工登记见 `docs/plans/plan-active.md`；模块历史归档总索引见 `archive/module-docs/README.md`。
