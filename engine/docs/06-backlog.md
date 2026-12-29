# engine 文档：待决事项与冻结决策

> 本文件是 `../copilot-instructions.md` 的拆分（2026-10-17），章节号（§八）保持不变。
> **定位（2026-12-29 整理，LLM 先读）**：按条目号 1–16 的**现行短登记**（状态 + 约束 + 守卫/入口）；历史过程、实测数字、敏感性验证在 `archive/module-docs/engine/backlog-history-2026-12-29.md`（保留原条目号）。
> 查某条“现在什么状态/改它要注意什么”读本文；查“当时怎么查/为什么”读归档。

## 八、已知未完成 / 待决事项

1. `ThreadUsageTracker` 口径 —— ✅ **已收尾（2026-11-10）**：输出三行结构（平台线程规模说明 + 各登记组件 + 并发读数指路），强调“平台线程数不是并发上限”；读不到 JVM 平台线程数打印“（读不到）”而非 0。守卫 `ThreadUsageTrackerTest`。下游 `MyRequestExecutor` 的注册属外部工程，不在本仓库处理。
2. **反序列化位置变化（行为差异，需知悉）**：`AdminMessageHandler` 改为 `MessageAsynHandler` 后，畸形 admin 包从“IO 线程抛异常→关会话”变为“lane 内捕获并记日志、会话不关”，与 CmdPb 异步处理器一致。
3. Admin 未使用形参与 `ConfigConst` 死常量 —— ✅ **已收尾（2026-11-23）**：形参已删；`ConfigConst` 8 个零引用常量已删；守卫 `ConfigConstNoDeadEntriesTest`、`ConfigWiringGuardTest`。相关：`getTransportEngineClassName` 已按类名反射创建（配错启动期抛并报类名/根因），`AttributeKey` 会话键改为 `static final`（`tcpSession` / `webSocketSession`）。
4. `SessionManager` 两处小遗留 —— ✅ **已清理（2026-10-13）**（无用返回值与未使用局部变量删除）。
5. **已删除的单例门面（A2，别再加回来）**：`ServerEngine` / `IServerEngine` / `DefaultServerEngine` 已删除——全局可改注入点 + 硬编码撒谎 API。将来若要“面向能力的窄接口”，先从 `Extension`、`MessageHandler`、`SessionManager` 等真实消费方反推，不先造引擎全能力接口。
6. **命令链构造期读配置会 NPE（已修，硬规则）**：`GameServerEngine` 构造期不得调用 `config.getXxx()`（`EngineConfig` 到 `CONFIG` 阶段才绑定）；需要配置值的命令传 `Supplier`/`IntSupplier` 或在自身 `_executeOnce()` 里取。
7. **生命周期扩展点已合并为一个**：`ServerObserver` 是唯一类型（四个钩子覆盖两个时点）；`MixServerListener` / `MixServerListenerGroup` / `DefaultServerObserver` 已删；`addMixServerListener` → `addServerObserver`。时点表与判据以 `observer/ServerObserver.java` 与 `observer/package-info.java` 为准。
8. **“未配置就 NPE”的启动阻塞（已修复）**：未配 `extensionFactory.observer` 回退 `DefaultExtensionObserver`；未配齐 admin 配置则两通道禁用（fail-closed）；CmdPb proto 路径缺失**启动期失败并点名缺键**；`AdminMessageHandler` 的 `clazz` 配置不生效但打 WARN（处理器表由代码决定）。守卫见各条历史记录。
9. 硬编码凭据 superAdmin 通道 —— ✅ **已修（2026-10-13，fail-closed）**：凭据全部外置到 `handler.yaml` 的 `admin` 段；未配齐即禁用通道，源码无凭据；字符串 switch 读取已整体删除，配置读取改为类型安全 getter。
10. **IP 黑白名单曾“配了没用”（已修）**：`EngineConfigYaml.ipWhiteFile` / `ipBlockFile` 已接线；区分“没配”（空集合）与“配了文件不存在”（WARN）；段按八位组写。守卫 `IPListConfigWiringTest`。
11. **UDP 会话认领** —— ✅ **九条决策已定稿、四批全部落地（2026-10-15～19）**：详见 `archive/module-docs/engine/udp-session-claim-2026-10-19.md`；现行协议/实现见 `engine/docs/config-and-transport/udp-session.md` §二十、`kcp.md` §二十二、`udp-claim.md` §二十·七–§二十·十；原遗留 D8/D9 均已闭环。注意仍存在的边界：伪造源地址可踢 UDP 会话、业务侧登录方法用 `Session` 签名约定（见 `udp-claim.md` §二十·八 / `engine/docs/architecture/contracts.md` §二十一）。
12. **KCP 定时器** —— ✅ **已从 10ms 全量扫描改为按会话按需调度（2026-12-07 落地）**：死链在定时器上检测（`KCP_DEAD_LINK`）；明文入站数据报复用读缓冲。实现与验证细节见归档 §12 与 `engine/docs/config-and-transport/kcp.md`。
13. **“会话 → 引擎”全局路由索引** —— ✅ **已落地（2026-12-07）**：热路径一次查表+校验；失效条件（会话表改分片/无锁）见归档 §13。
14. **P2-4：强类型 PB 分发不做；帧压缩已落地（S1–S3）**：
    - 强类型 PB 分发：**判定不做**（无静态 PB 类可登记；实测成本占比 0.1%–0.6% 单核；失效条件：单机 CmdPb 入站常态 >5 万条/秒再先做 baseline）。
    - 帧压缩：**S1–S3 已落地**（解压外层 103、压测端开关 `--compress-min-bytes`、服务端按端点配置出站压缩、会话级 8MB/s + 进程级 64MB/s 预算、连续 10 次解压失败关会话、明文请求指标 `onCleartextCmdPbRequest`）；`requireCompressedRequests` 明确不做。设计见 `engine/docs/07-frame-compression.md`（入口），调参判据见 `engine/docs/frame-compression/tuning.md` §七，客户端契约见 `docs/reference/user-guide/client.md` §5.5 / §5.6。
    - 已知遗留：`minBodyBytes` 看不出熵（已压缩内容白花 deflate）。
15. **P2-3 内部组件去引擎耦合** —— ✅ **已收窄并到此为止（2026-12-07～12-11）**：`NewSessionHandler` / `SessionScheduler` / `SessionManager` / `AdminMessageHandler` / `CmdPbMessageHandler` 五片已完成；`AbstractInboundHandler` 审计判定不做；`MessageHandlerFactory` 受公开反射构造契约 `(byte, boolean, GameServerEngine)` 约束，不再抽。若将来要动，先提供新工厂接口并保留旧构造器一个版本周期。
16. **D5 序号体系冻结为“未接线的扩展点”（2026-12-27）**：`MonotonicMsgSeqGenerator` 保留但不接线，业务登录不设置序号生成器、协议不启用序号校验；将来启用需先做业务登录接线与客户端协议约定，再单独排期。
