# S3 施工设计：协议演进门禁（字段号与 cmd 冻结）

> 日期：2026-12-25。
> 状态：**✅ 已完成并验收（2026-12-30）**；证据 `archive/reports/s3-protocol-gate-2026-12-30.md`（含 L2 5223/0/0/2、§4.1 静态守卫与故障注入）。原状态：施工设计，已评审确认（2026-12-27）、待实施；实施记录见 §8。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：新增字段号基线 `proto/baseline/field-numbers.txt` + `ProtoValidator.validateBaseline`（删字段/改号/改类型/复用已发布号即拒绝）+ cmd 号段表登记校验 + CI `--check` 门禁 + PR 三步兼容证明；命令行与网页 `/api/check` 共用校验；基线仅在阶段三经审批刷新；不改线格式与现有字段号/cmd。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5。
> 范围表：`docs/plans/todo/canary-release-scope-and-upgrade-plan-2026-12-24.md` B2/C2、§3.3。
> 前置事实：`proto/README.md:174-200`、`tools/proto-gen/.../ProtoValidator.java`、`tools/proto-gen/.../ProtoGenMain.java`。

## 1. 目标与非目标

**目标**：把「协议不按账号灰度、字段号/cmd 冻结、三步兼容切换」从文档约定变成**生成期可执行的门禁**，防止滚动重启与新旧进程组并存期间出现解码错乱。

**非目标**：
- 不改 `.proto` 线格式、不改任何现有字段号或 cmd；
- 不实现灰度分流协议（协议演进一律走向后兼容，见范围表 B2）；
- 不重写 `tools/proto-gen` 的生成/网页工具。

## 2. 现有事实与缺口

| 已落地 | 缺口 |
|---|---|
| `proto/README.md:174-200`：字段号冻结、cmd 号段分配（`0_*`/`90_1_*`/`90_2_*` 已用冻结）、段内区间规则、三步切换描述 | 三步切换未写成 PR 门禁与检查清单 |
| `tools/proto-gen/.../ProtoValidator.java:9-20,39-110`：单文件 `@req/@resp` 成对、`@req-oneway` 冲突、跨文件 cmd 重号校验；`ProtoGenMain.java:54-66` `--check` 比对磁盘产物一致性；`ProtoValidatorTest.java:76,102` 重号用例 | **不校验「已发布字段号是否被改号/改类型/删除」**：`protoc` 会重新生成产物，`--check` 也只比对 `.proto` ↔ 产物一致，不比对历史 `.proto` |
| `mainserver` 的 `MailProtoContractTest` 等契约测试钉住部分 cmd ↔ 映射 ↔ 字段号 | 只覆盖个别业务面，不是全仓统一门禁 |

## 3. 三步切换流程（写入 PR 检查单）

| 阶段 | 内容 | 允许的操作 |
|---|---|---|
| 阶段一 | **接收端先支持双版本**（旧字段给默认值，新字段可选） | 只追加新字段/新 cmd；不改已有字段号、类型、名称语义；不删字段 |
| 阶段二 | **发送端切换**到新格式（此时所有接收端已兼容） | 发送端开始填新字段/发新 cmd |
| 阶段三 | **确认全量旧发送端消失后**清理兼容代码 | 才可删除旧字段兼容分支与旧 cmd 接收逻辑；保留字段号永不复用 |

**PR 必填兼容证明**（涉及 `.proto` 的 PR 模板项）：
1. 改动类型（新增字段 / 新增 cmd / 清理兼容，三选一）；
2. 对应的阶段与全量上线证据（阶段二要求阶段一已全量；阶段三要求旧发送端清零）；
3. 字段号/cmd 未复用、未改类型、未改语义的声明；
4. `protoc` + `ProtoGenMain --check` + 相关 `ProtoContractTest` 已通过。

## 4. 具体代码/工具改动

### 4.1 `tools/proto-gen` 增加「基线字段号门禁」

- 新增基线快照文件 `proto/baseline/field-numbers.txt`（由当前已发布 `.proto` 一次性生成），格式：`文件路径 | message 名 | 字段名 | 字段号 | 类型`。由脚本 `scripts/gen-proto-baseline.mjs` 生成与刷新（刷新只在阶段三允许、且需审批）。
- `ProtoValidator` 增加 `validateBaseline(...)`：
  - 对每个在基线中出现的 `(file, message, fieldNumber)`：
    - **字段号消失** → 报错「已发布字段号不得删除」；
    - **字段名/类型改变** → 报错「已发布字段号不得改号/改类型」；
    - **字段号被另一个字段复用** → 报错「已发布字段号不得复用」。
  - 新增字段（基线里没有的字段号）一律通过；只追加是唯一合法演进。
  - cmd 号冻结已由 `validateAcrossFiles` 与 `proto/README.md` 号段表保证；新增 cmd 需同步更新 `proto/README.md` 号段表（可由 `--check` 检查号段表登记）。
- `ProtoGenMain --check` 纳入基线校验，退出码 1 即为门禁失败；`ProtoGenPipeline.Mode.CHECK` 与网页 `/api/check` 共用同一校验入口，避免命令行与网页结论不一致（沿用 `ProtoGenPipeline.java:19` 的设计意图）。

### 4.2 号段表登记校验

- `ProtoValidator` 解析 `proto/README.md` 的号段表（`0_*`…`9_*`、`90_1_*`、`90_2_*`）：
  - 出现未登记的新第一段（如 `A_*`）且 README 未更新 → 报错；
  - 使用「预留/未分配」段且 README 未改为「已用」→ 报错。
- 验收：`ProtoValidatorTest` 增补「新第一段未登记被拒」「预留段未改状态被拒」。

### 4.3 CI / 本地门禁接线

- 根 POM 或 CI 脚本增加一条检查：`java -cp ... ProtoGenMain --platform-root=. --check`（S3 验收时确认实际命令与模块入口）。
- 与 `MailProtoContractTest` 等既有契约测试并行执行；任何一项失败禁止合入。
- 与 M0–M3/服务端灰度联动：新旧进程组并存期依赖字段号冻结；进行阶段二/三切换前必须确认 M3 的 `release_group` 观测与回滚就绪。

## 5. 测试清单

| 用例 | 验证 |
|---|---|
| `ProtoValidatorTest` 增补：删除已发布字段 | `--check` 失败并给出具体 file/message/fieldNumber |
| `ProtoValidatorTest` 增补：改字段名/类型 | 拒绝 |
| `ProtoValidatorTest` 增补：复用已发布字段号 | 拒绝 |
| `ProtoValidatorTest` 增补：只追加新字段 | 通过 |
| `ProtoValidatorTest` 增补：新第一段未登记 / 预留段未改状态 | 拒绝 |
| 回归 | `tools/proto-gen` 3 个测试类 + `MailProtoContractTest` + `DoudizhuProtoContractTest` + `RoomProtoContractTest` |

## 6. 风险与边界

1. **基线维护成本**：首次生成基线后，只有合法新增/阶段三审批才刷新；基线文件本身纳入 code review。
2. **存量历史债**：若当前仓库已有「基线后改过字段号」的历史演进，S3 上线时先以当前已发布版本为基线，从 S3 生效日起冻结，不追溯历史。
3. **gRPC 与内部 `.ds` 覆盖**：`proto/README.md:177` 指出 gRPC `package` 在线上字节里必须冻结；S3 的基线校验同样覆盖 gRPC `.proto` 的 `(file, message, fieldNumber)`，不只 `@cmd` 标签文件。
4. **不阻断紧急热修**：安全封堵/全量故障修复（范围表 B4/B5）走全量兼容发布，不依赖灰度；协议门禁对紧急修复同样生效，除非走显式审批的应急通道。

## 7. 验收标准

- `.proto` 的字段号删除、改类型、复用在 `--check` 与网页 `/api/check` 均被拒绝，提示具体位置；
- 只追加新字段/新 cmd 且同步更新号段表可通过；
- CI/本地门禁命令与现有契约测试共同执行，全绿；
- `proto/README.md` 增补 PR 兼容证明检查单与阶段一/二/三流程，口径与范围表 §3.3 一致。

## 8. 实施记录（2026-12-30，已完成）

- 基线：`proto/baseline/field-numbers.txt`（354 字段，格式 `文件路径 | message | 字段名 | 字段号 | 类型`），由 `node scripts/gen-proto-baseline.mjs`（`ProtoGenMain --emit-baseline`）生成/刷新。
- 校验：`ProtoValidator.validateBaseline`（删字段/改名或复用/改类型/改 repeated 即拒，只追加通过）+ `validateCmdRegistry`（cmd 首段须在 `proto/README.md` 号段表登记且「已用」）；`ProtoGenPipeline` 全模式执行，命令行 `--check` 与网页 `/api/check` 同一入口。
- 门禁命令：`node scripts/check-proto-gate.mjs`；`docs/current/verification.md` 协议门禁行已更新。
- 同批清理（守门文档 §3 步骤 1）：`enterByTicket` / 房间票据链路与 `MatchResultNotify.linkMode`（`room.proto` 字段 3 永不复用、`MatchFoundCodec` v2）已删除；`RiskSnapshot` 只保留 `entity=` 文本（v1 `level=` 编解码与双写已删）。
- 证据：`archive/reports/s3-protocol-gate-2026-12-30.md`。
