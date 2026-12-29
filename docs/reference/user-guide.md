# 使用手册（接入 / 配置 / 运维 / 压测）—— 入口与索引

> **定位（2026-12-29 重组，LLM 先读）**：本文件是使用手册的**入口**（§0 六条硬事实 + 目录 + 文末相关文档）；正文已按主题拆到 `docs/reference/user-guide/`。小节号沿用原文，跨文件引用按原编号在目录里定位；按需进对应文件，不必通读。
> 原 163 KB 单文档 → 本入口 + 9 份主题文档（每份约 6–30 KB）。面向使用者：只讲「怎么用 + 为什么这样用 + 看到这个现象该改什么」；内部实现见 `engine/docs/`、`windowbench/docs/`、`mainserver/docs/`。
> 文中所有命令都在本仓库实测过（2026-10-20，Windows / JDK 25 / 回环）；路径以仓库根 `<repo>` 为例。无独立历史章节；旧配置口径以文内「已退出 / 不再」标注及 `docs/current/decisions.md` 为准。

## 目录

| 章节 | 文档 | 内容 |
|---|---|---|
| §0 | 本文件 | 六条硬事实（不知道就会卡住） |
| §1–§2 | `docs/reference/user-guide/start.md` | 三条上手路径、起一个引擎（详细） |
| §3.1–§3.4、§3.6 | `docs/reference/user-guide/config-engine.md` | 配置来源与覆盖顺序、`engine.yaml` / `transport.yaml` / `handler.yaml`、actor 额度扩容落库 |
| §3.5、§3.5a、§3.5b、§3.7 | `docs/reference/user-guide/config-game.md` | 游戏服内容表配置、运营参数、actor 运行时配置、玩家邮箱 |
| §4 引子、§4.1、§4.4、§4.5 | `docs/reference/user-guide/tasks-ops.md` | 战区发布进程、分片库批量 DDL（`DdlBatchMain`）、`sql-console` |
| §4.2 | `docs/reference/user-guide/tasks-gm-admin.md` | GM / 管理命令（admin 通道） |
| §4.3 | `docs/reference/user-guide/tasks-gm-web.md` | GM 管理端（`gm` 后端 + `gm-web` 前端） |
| §5 + 接入监控 | `docs/reference/user-guide/client.md` | 客户端接入（线上契约）、接入监控（`EngineMetrics`） |
| §6 | `docs/reference/user-guide/windowbench.md` | 压测怎么用（`RunOwnEngineBaseline`） |
| §7–§8 | `docs/reference/user-guide/troubleshooting.md` | 排障（症状 → 原因 → 动作）、已知边界 |
| 附 | 本文件 | 相关文档在哪 |

## 0. 先看这一页：六条硬事实

这六条是"不知道就会卡住"的部分，其余都可以按需查。

| # | 事实 | 不知道的后果 |
|---|---|---|
| 1 | **引擎只用 SLF4J 门面，日志绑定由你提供** | 启动失败，而且失败原因被 NOP logger 吞掉：只看到"引擎启动失败"，上方一行日志都没有 |
| 2 | **配置路径优先取系统属性**；`mainserver` 未传 `-D` 时自动补模块自带的 `classpath:mainserver-config/`（显式 `-D` 仍然优先） | 改了外部 `config/engine.yaml` 却不生效 —— 因为你没传 `-D`，进程读的是模块自带那份 |
| 3 | **配了就必须生效**：`tls` / `kcp.aead` / `perSessionKeys` 缺键一律**启动期失败** | 不会有"以为加密了、其实明文"这条路径，但会"少配一个键就起不来" |
| 4 | **UDP / KCP 是两条通道**：可靠通道（TCP/WS）登录发凭证 → 数据通道认领 | 不做认领，数据通道上连心跳都收不到（引擎整包丢弃） |
| 5 | **帧格式 `[4字节长度][1字节类型][消息体]`**（长度 = 类型+消息体，大端） | 长度算错 → 半截帧 → 数据报被丢弃并计数 |
| 6 | **浏览器连不上裸 UDP / KCP**（H5 只能走 WebSocket/wss） | 把"支持 H5"当成选 UDP 的理由，做完发现前端用不了 |

---

## 附：相关文档在哪

| 想了解 | 看 |
|---|---|
| 引擎内部结构、生命周期、并发约定 | `game-platform/engine/docs/02-architecture.md` |
| 传输与配置的**设计取舍**（为什么这样配） | `game-platform/engine/docs/03-config-and-transport.md` |
| 协议层、日志链路字段 | `game-platform/engine/docs/04-protocol-and-logging.md` |
| 踩过的坑（改代码前必读） | `game-platform/engine/docs/05-pitfalls.md` |
| 压测工具的测量口径与陷阱 | `game-platform/windowbench/docs/03-results-and-config.md` |
| 自有引擎基准的全部细节 | `game-platform/windowbench/docs/04-own-engine-baseline.md` |
| 舰队（fleet）模式 | `game-platform/windowbench/docs/02-fleet-load.md` |
| 第三方许可（KCP 是 MIT 移植） | `../THIRD-PARTY-LICENSES.md`（在 `game-platform/` 下；仓库根其它目录不适用本许可） |
