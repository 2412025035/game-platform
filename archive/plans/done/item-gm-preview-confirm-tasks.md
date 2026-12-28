# 物品 GM 预览确认与可靠重放 - 实施计划

> **状态**：✅ Task 1–8 已完成（2026-12-22）。`mainserver -am` 初次失败后已重编并于 2026-12-21 全聚合通过（14 modules、6104 tests、0 failures/errors、164 skipped）；2026-12-22 真实资产页面派发 E2E 在隔离 MySQL/GM/Peer/Edge 环境通过。

## Task 1: 将命令判重提前到余额与定义演算之前

- **Status**: `completed`
- **Completion Evidence**:
  - `UserItemService.grant/reduce` 先以原始合并清单构造命令并判重，再进行定义/余额 plan；新增 grant 定义失效重放、reduce 余额不足重放、冲突先于定义查询 3 条回归。
  - 2026-12-13 在 `platform-results/2026-12-13_item-gm-preview-confirm/isolated`（HEAD 6241b83 隔离工作树，仅复制本任务 3 个文件）运行 `mvn.cmd -q -pl :mainserver -am test -Dtest=UserItemServiceTest,UserItemExchangeServiceTest,PeerItemGrantOperationTest -Dsurefire.failIfNoSpecifiedTests=false`，退出码 0。具体条数待 Task 7 汇总 XML。
  - 当前工作区并行邮件 WIP 导致 misc/mainserver 测试编译失败，未修改这些无关文件；隔离树用于排除干扰。
- **Priority**: high
- **Depends On**: None
- **Description**:
  - 在 `UserItemService.grant/reduce` 中先基于原始、规范化物品清单构造命令身份与摘要并查询 `ItemCommandRecordStore`；命中同摘要记录时直接恢复原 `ItemResult`，不得先调用 `plan`、读取当前余额或要求定义仍存在。
  - 同键不同载荷仍抛 `ItemCommandConflictException`；保持 `context` 状态机可完成重放返回，不允许同一 context 再执行真实写入。
  - 保留兑换 `:d` 的整单摘要参数与旧版兑换记录兼容；兑换编排已有的双侧预检不能被绕过。
  - 不改变只记录成功命令、拒绝命令可按新状态重新求值的既有语义；本任务只提前“已有成功记录”的判定。
- **Acceptance Criteria Addressed**: AC-1, AC-9
- **Test Requirements**:
  - `rule` TR-1.1：已成功 grant 后令定义停用/删除或余额达到新上限，同 id 同载荷重试返回原 `SUCCESS`，余额、审计和命令记录数量不变；证据为 `UserItemServiceTest` 或 `PeerItemGrantOperationTest` 的确定性用例。
  - `rule` TR-1.2：已成功 reduce 后改变余额至不足，重试仍返回原结果且不再次扣减；同 id 改数量在定义变化后仍为 `COMMAND_CONFLICT`。
  - `rule` TR-1.3：`UserItemExchangeServiceTest` 全部通过，覆盖 `:d` 整单摘要、已完成单不因定义停用而改判、旧版 `:d` 且 `:g` 缺失时 `NEEDS_RECONCILE`。
  - `rule` TR-1.4：做一次去掉提前判重的 1:1 敏感性验证，至少一条“满上限/定义变化后重放”断言转红，随后恢复。
- **Notes**: 原始意图摘要必须包含 `userId`、`reason`、完整方向与规范化物品行；不得使用溢出后的实发数量。

## Task 2: 固定命令投递路径并演进 grant 线契约

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-21：`PeerItemGrantOperation.GrantService.grant` 对携带 `ItemGrantConfirmation` 的请求按 `confirmation.deliveryPath()` 固定投递路径（`MAIL` 一律走 `mailOffline`，`INVENTORY` 一律经 `UserItemWriteGate` 写库存，不再按本次在线状态重判）；`confirmation == null` 的 v1 请求保留原「按本次在线状态判定」兼容行为。
  - `PeerItemGrantOperationTest` 新增 3 条路径固定用例（`fixedInventoryPathRetryStaysInventoryAfterUserGoesOffline`、`fixedMailPathRetryStaysMailAfterUserComesOnline`、`fixedMailPathGoesToMailEvenIfUserIsOnline`），全类 26 条通过；`ItemGrantCodecTest` 16 条通过（v1/v2 往返、非法版本/长度/项数/尾字节）。
  - `PREVIEW_STALE` 由 `ItemPreviewStaleException.REASON` 返回；`PREVIEW_EXPIRED` / `PREVIEW_REQUIRED` 是 GM 侧结果码，随 Task 4/5 的确认状态机与直接提交拦截落地。
- **Priority**: high
- **Depends On**: Task 1
- **Description**:
  - 在 `ItemGrantRequest` 增加可空的 `deliveryPath` 与首执⾏预览上下文（路径、预览摘要、缓存实例、缓存修订、定义摘要、是否需要新鲜度守卫）；`ItemGrantCodec` 支持请求 v1/v2，应答保持旧格式或采用经兼容验证的版本协商，不允许旧 GM 因新应答无法解码。
  - `PeerItemGrantOperation` 对新 GM 命令使用已固定的 `INVENTORY` / `MAIL` 路径；首执⾏按预览上下文校验，后续重试先查历史命令，再决定是否需要守卫，不得重新按在线状态选择路径。
  - `MAIL` 继续使用 `sourceCommandId=commandId` 的唯一键与既有邮件正文/附件；`INVENTORY` 继续经 `UserItemWriteGate`。
  - 旧 v1 请求未携带路径时保留原“按本次在线状态判定”的兼容行为；新 GM 的确认入口不得走该兼容分支。
  - 明确 `PREVIEW_STALE`、`PREVIEW_EXPIRED`、`PREVIEW_REQUIRED` 的机器可读结果；部署故障与未知结果仍不得被写成确定未执行。
- **Acceptance Criteria Addressed**: AC-2, AC-5, AC-7
- **Test Requirements**:
  - `rule` TR-2.1：首次 INVENTORY 后把在线检查改为 false，同 id 重试仍只走库存，不新增邮件；首次 MAIL 后改为 online=true，同 id 重试仍只走邮件，不写 `user_item`。
  - `rule` TR-2.2：同 id 同载荷重复执行和邮件重投均只有一份资产结果；不同载荷仍冲突。
  - `rule` TR-2.3：v1 请求解码、v2 请求往返、非法版本/超长字段/超项数/尾部字节用例通过；旧构造函数与现有内部调用测试通过。
  - `rule` TR-2.4：首执⾏上下文失配返回 stale 且无库存/邮件副作用；已有命令记录的重试先返回原结果，不因当前修订失配而改判。
- **Notes**: 预览上下文不是持久化修订或跨进程锁；不得把它描述成通用乐观并发控制。

## Task 3: 新增所有者侧真实预览操作

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-21：`PeerItemPreviewOperation` 已在 `PeerExtension.registerUserItemOperations` 登记（物品写服务可用时，与发放/兑换同一处）；非法 userId / 物品行 / 类型 / 原因统一回 `BAD_REQUEST`（不再折成 `FAILED`）。
  - 修复两处既有缺陷：预览的 `currentAmount` 占位恒为 0（现由 `UserItemService.Plan` 记录发放前持有量并按索引映射到 `ItemPreviewReply.Row`）；`UserItemService.inspectGrant` 成功后调用 `setReplayed()` 触发状态机异常（现以只读演算专用的 `ItemChangeContext.setPreviewed()` 封口，不冒充重放）。
  - 新增 `PeerItemPreviewOperationTest` 10 条（在线 clamp/当前余额、reject 不连坐 + convert、mail 溢出、离线 MAIL、未装配抛错、非法入参、错口令、预览与真实发放结果一致）与 `ItemPreviewCodecTest` 11 条；物品面回归 misc 47（7 跳过）/ server-rpc 48 / mainserver 206（11 跳过）0 失败。
  - 预览摘要（绑定规范化意图 + 路径 + 所有者上下文 + 定义摘要 + 预览结果 + 过期时间）随 Task 4 的预览草稿持久化生成。
- **Priority**: high
- **Depends On**: Task 2
- **Description**:
  - 在 `server-rpc` 增加独立的 `user.item.preview` 契约、请求/应答和 codec，并在 mainserver 物品写服务可用且通过 token 校验时登记。
  - 在目标用户的 `UserItemWriteGate` 串行上下文中读取当前不可变库存与相关定义，调用现有 `ItemGrantPlanner`/同一套发放映射生成逐项预览；不得在 GM 复制上限、溢出或折算算法。
  - 返回 `INVENTORY` / `MAIL` 路径、在线状态、读取时间、缓存实例标识、缓存修订、定义摘要、每项 requested/granted/overflow/policy/mailed/converted/remainder/rejected，以及整单是否可执行和原因。
  - 离线 MAIL 预览返回完整附件与“领取时再演算”的明确提示，不伪造当前背包预计实发；邮箱不可用或定义/配置故障要与空预览区分。
  - 生成可绑定确认的预览摘要；摘要覆盖规范化意图、路径、所有者上下文、定义摘要、预览结果与过期时间。
- **Acceptance Criteria Addressed**: AC-3, AC-4, AC-9
- **Test Requirements**:
  - `rule` TR-3.1：clamp、mail、reject、convert 各至少一个确定性用例，预览数值与真实 `UserItemService` 执行计划一致；`reject` 不连坐同命令其它物品的既有口径保持。
  - `rule` TR-3.2：在线预览一次取得同一不可变快照及修订；离线预览只返回邮件附件与领取时演算提示；未装配物品服务返回明确不可用而非空背包。
  - `rule` TR-3.3：定义缺失/停用、数值溢出、非法 userId/物品、超长载荷和越权请求均有明确拒绝，且不产生库存、邮件或命令记录。
  - `rule` TR-3.4：预览期间同用户其它写入不能插入“读修订/余额 → 生成结果”的串行区；并发测试或可注入调度证据覆盖该边界。
- **Notes**: 可复用 `UserItemService` 内的计划逻辑，但不得通过执行真实发放再回滚来“预览”。

## Task 4: GM 预览草稿、确认绑定与状态机持久化

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-21：GM 命令持久化真实所有者预览及固定路径；`PREVIEW` 默认 5 分钟，仅 digest 匹配且未过期的条件更新可进入 `ACCEPTED`；首次派发复核上下文，stale 定案拒绝；未确认草稿不能 retry，旧 `ACCEPTED` 保留兼容。
  - 服务测试覆盖持久预览、确认后单次派发、错误摘要、过期、stale、业务拒绝/不可用不落可确认命令、并发确认只派发一次；JDBC 条件更新用例已编译，真库部分因未配置 GM DB 属性跳过。
- **Priority**: high
- **Depends On**: Task 3
- **Description**:
  - 扩展 `gm_item_command` 与 `GmItemCommand`：新增 `PREVIEW`（待确认）状态、`DeliveryPath`、`PreviewDigest`、`PreviewResult`、`PreviewContext`（或等价规范化字段）、`PreviewExpiresAtMs`、`ConfirmedAtMs`；保留完整 `ItemsText` 与原 `PayloadDigest`。
  - 新增 preview 应用服务：权限校验后向所有者请求预览，生成一次 `commandId`，先持久化完整预览再返回；管理库不可用时不向游戏服发起预览写以外的任何资产操作。
  - 新增 confirm：在同一管理库条件更新中校验 `commandId + operator 范围 + PayloadDigest + PreviewDigest + PREVIEW + 未过期`，成功后标记已确认并复用现有 `claimForDispatch`/`dispatch` 同步执行。
  - `retry` 不得直接派发 `PREVIEW`；已确认 `ACCEPTED/UNKNOWN/PROCESSING` 沿用原路径和载荷。重复确认终态只返回当前命令。预览过期、摘要不符、状态不符、stale 分别映射可识别结果。
  - 首次派发携带预览上下文；后续重试不得因在线状态改变路径。对未知结果保持 `UNKNOWN`，只有拿到权威结果或确定的业务拒绝才定案。
  - 为旧 `ACCEPTED` 行保留迁移兼容：视为旧流程已授权命令，可按旧协议 retry；不伪造历史预览字段。
- **Acceptance Criteria Addressed**: AC-2, AC-3, AC-4, AC-5, AC-9
- **Test Requirements**:
  - `rule` TR-4.1：状态顺序为 `insert:PREVIEW → confirm:ACCEPTED/PROCESSING → finish:*`，预览时 `client.grant` 调用次数为 0；确认后恰好一次同步派发。
  - `rule` TR-4.2：错误 previewDigest、过期、非 PREVIEW、不存在命令、重复确认、终态 retry、未确认 retry 均符合预期，且不会新增资产副作用。
  - `rule` TR-4.3：FakeStore 与 `JdbcGmItemCommandStore` 的条件更新语义一致；真实 MySQL 可用时验证 insert/find/confirm/claim/finish 和重复 DDL。
  - `rule` TR-4.4：RPC 超时/不可达仍为 `UNKNOWN`，同 id、同载荷、同路径 retry；业务拒绝与 `NOT_CONFIGURED` 不被误记为未知。
  - `rule` TR-4.5：两个并发 confirm/retry 只有一方 claim 成功；`PROCESSING` 未过租约不二次派发，过期租约仍按原身份重试。
- **Notes**: 预览 TTL 默认 5 分钟；时间由可注入时钟提供，测试不得 sleep 等待真实过期。

## Task 5: GM HTTP 接口与权限闭环

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-21：新增 `/preview` 与 `/{commandId}/confirm`；旧直接 POST 固定返回 409 `PREVIEW_REQUIRED`；preview/confirm/retry 显式要求 `GM_OPERATOR`，读取保持 viewer 可用；确认与重试均校验目标范围。
  - `GmApplicationTest` 验证 viewer 对 preview/confirm/retry 的 403、旧入口拦截及不可用对端不伪造预览；控制器用例覆盖确认越权在派发前拒绝。匿名请求按当前 Basic Auth 行为返回 401。
- **Priority**: high
- **Depends On**: Task 4
- **Description**:
  - 将 `POST /api/gm/item-commands` 改为“创建预览”或新增 `/preview` 端点并让旧直接提交返回 `PREVIEW_REQUIRED`；新增 `POST /api/gm/item-commands/{commandId}/confirm`，保留 `GET` 与 `/{commandId}/retry`。
  - 预览、确认、重试都从 `Authentication` 获取操作员并执行 `GmItemScopePolicy`（目标 userId + 完整 items）；确认还必须校验请求中的预览摘要，不信任浏览器提交的 operator、路径或修订作为授权依据。
  - 在 `GmSecurityConfig` 中显式给预览/确认/重试写接口配置 `GM_OPERATOR`，GET 保持 `GM_VIEWER`；错误映射区分 400、403、404、409/410（按现有风格选择并文档化）、503。
  - 控制器响应包含页面所需预览与确认字段；不暴露内部 token、JDBC 信息或完整异常堆栈。
- **Acceptance Criteria Addressed**: AC-3, AC-4, AC-5, AC-7
- **Test Requirements**:
  - `rule` TR-5.1：匿名 403、viewer 不能预览/确认/重试、operator 可以；受限区服/物品在创建预览、确认和 retry 三处均被 403 拦截且无命令/资产副作用。
  - `rule` TR-5.2：直接旧提交不能绕过预览；错误摘要/过期/stale 映射为明确 4xx 或业务命令结果，管理库/对端不可用仍为 503/UNKNOWN 的既有正确分类。
  - `rule` TR-5.3：HTTP/控制器测试验证操作员只来自认证会话，请求体伪造 operator 不生效。
- **Notes**: 若改变现有 HTTP 状态码，同步更新 gm README 与前端错误处理。

## Task 6: GM Web 预览、确认与结果视图

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-21：GM Web 完成两步操作、逐项结果/路径/摘要/有效期展示、stale/过期重预览提示、unknown 原 id retry、mailed 与缓存口径说明；按认证角色隐藏只读写操作。
  - 2026-12-22：本机 headless Edge 使用隔离 mock API 完成页面预览→确认交互；页面显示目标、数量、预计结果和待确认状态，确认后显示 `COMMITTED / SUCCESS`。截图：`platform-results/2026-12-22_generic-item-system/gm-grant-preview-mock.png`。该检查不访问后端或真库，不代表真实资产派发 E2E。
  - 首次目视检查发现预览描述标签过窄、中文逐字换行；已设置标签最小宽度并复查截图。`npm run build` 成功；使用 JDK 25 执行 `mvn.cmd -q -pl gm-web test`，`GmWebBundleTest` 4 条通过。
- **Priority**: medium
- **Depends On**: Task 5
- **Description**:
  - 修改 `GrantView.vue`、`api.js`、`i18n.js`：提交表单后先调用预览，展示目标、原因、规范化物品、路径、当前余额/预计实发/溢出/折算、有效期和命令 id；操作员二次点击“确认执行”后才调用 confirm。
  - 处理 `PREVIEW_STALE`、`PREVIEW_EXPIRED`、`PREVIEW_DIGEST_MISMATCH`：使旧预览失效并引导重新预览，不保留可继续确认的按钮。
  - 区分 `SUCCESS`（所有者已接受库存变更，未宣称已刷库）、`MAILED`（已入邮箱待领取）、`UNKNOWN`（按原 commandId 重试）、`REJECTED` 和 `COMMAND_CONFLICT`。
  - 保留按 commandId 查询、未定案列表和原身份 retry；`PREVIEW` 不混入“未定案需重试”列表，可在查询详情中显示待确认与过期状态。
  - 中英文案同步，不使用 `v-html` 渲染操作员或物品输入。
- **Acceptance Criteria Addressed**: AC-6, AC-9
- **Test Requirements**:
  - `rule` TR-6.1：`npm run build` 成功，生成资源被 `gm-web` 打包；`GmWebBundleTest` 通过。
  - `rule` TR-6.2：组件逻辑或可执行的 HTTP/页面测试覆盖预览→确认、stale 后重新预览、unknown 原 id 重试、mailed 和只读权限；若仓库无前端组件测试设施，至少完成构建 + 后端契约测试 + 浏览器/人工页面检查，并如实记录未自动化部分。
  - `rubric` TR-6.3：结果可理解性；scale 1-5；1 = 仍只有一个提交按钮且成功/邮件/未知混用；3 = 有预览弹窗但 stale/unknown 提示不清；5 = 操作员在确认前能看见全部关键后果，异常后知道该重新预览还是原 id 重试；阈值 >= 4；证据为页面截图/检查记录与最终代码。
- **Notes**: 不引入新的前端依赖或测试框架，除非现有构建设施已经支持。

## Task 7: 数据库迁移、真库与全量回归验证

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-22：基础 schema 与逐列 `information_schema` 幂等迁移已应用到配置的 `platform_gm`，连续执行两次成功；6 个预览字段均存在且可空，不回填旧命令。显式以 `-Dgm.db.properties=gm-db.properties` 读取 `gm/gm-db.properties` 后，`JdbcGmItemCommandStoreTest` 真库 8/8 通过。该属性仍是有意保留的真库测试 opt-in，参数盘点另立计划。
  - GM 默认全量 `mvn.cmd -q -pl gm test`：460 tests，0 failures / 0 errors / 41 skipped（外部数据库用例缺省跳过）。物品面定向回归：misc 47（7 skipped）、server-rpc 48、mainserver 206（11 skipped），0 failures；mainserver 单模块全量 1360 tests，0 failures / 0 errors / 30 skipped。
  - **首次验证结果**：`mvn.cmd -q -pl mainserver -am test` 当时因上游 `data-support` 的旧 Redis 错误桩编译失败；该问题由后续全聚合复测解决（见下）。当时 GM Web 构建、bundle tests 及 mock API 浏览器交互检查通过，真实页面派发尚未执行。
  - **后续复测（2026-12-21 18:40）**：先前错误来自 `data-support/target/classes` 中携带 `Unresolved compilation problem` 的旧编译错误桩；JDK 25 Maven 重编生产/测试源码后，原命令 `mvn.cmd -B -pl mainserver -am test` 全聚合 `BUILD SUCCESS`，14 个 reactor 模块、518 suites / 6104 tests、0 failures、0 errors、164 skipped。未修改 Redis 源码或依赖配置。
  - **真实页面派发 E2E（2026-12-22）**：日志确认首次写请求 403 的原因是 Spring 登录后轮换 CSRF token、前端仍持有旧 token；`api.js` 已改为登录前后刷新，并新增 Node 回归测试（`npm test` 1/1）。Edge 159 使用构建后的 `gm-web/dist` 登录真实 GM，通过 Peer RPC 操作隔离 MySQL：离线 `180000001` 产生唯一 `MAILED` 邮件，确认两次仍 `AttemptCount=1`，领取一次成功、重复领取 `NOT_CLAIMABLE`；在线 `180000002` 得到一条库存、一条命令与一条 `GM_GRANT` 流水。GM 审计中预览与两条确认路径均各记录两次 200。完整记录及四张预览/确认截图位于 `platform-results/2026-12-21_item-e2e/`；退出后 Edge、GM、Peer、MySQL 与临时目录均已清理。
  - `git diff --check` 收尾复核；未创建 Git commit。
- **Priority**: high
- **Depends On**: Task 6
- **Description**:
  - 更新 `db/schema/13-platform_gm.schema.sql` 的建表与幂等补列；已有库通过 `information_schema + PREPARE` 逐列迁移，不删表、不重建、不回填虚假预览。
  - 更新 `database-schema.md` 对应表结构、状态与升级说明；检查 `StorageModeCoverageTest` 不受影响（本轮不新增玩家资产表）。
  - 运行 RPC codec、物品服务、写闸、跨重启、GM 服务/控制器/JDBC、GM Web 定向测试，再运行可行的 mainserver 全量与聚合构建。
  - 对缺省跳过的真实 MySQL 用例给出跳过原因；若 Docker/MySQL 可用，执行 GM 迁移和关键真库用例。不得把未运行的真库、双 JVM 或浏览器 E2E 写成已通过。
  - 保存命令、退出码、测试总数/失败/错误/跳过与必要产物到 `platform-results/2026-12-13_item-gm-preview-confirm/`（若创建证据目录，仅放测试输出，不提交无关大文件）。
- **Acceptance Criteria Addressed**: AC-7, AC-8
- **Test Requirements**:
  - `rule` TR-7.1：所有新增/受影响测试 0 失败、0 错误；`server-rpc`、`gm`、`gm-web` 构建成功，mainserver 物品面测试通过。
  - `rule` TR-7.2：DDL 在空库与已存在旧 `gm_item_command` 表上均可重复执行；旧行预览字段为 NULL 且旧 retry 路径可读。
  - `rule` TR-7.3：测试汇总记录实际总数与跳过数；如全量被并行邮件 WIP 阻断，保存首个编译/测试错误与归属证据，并明确隔离运行了哪些改动面测试。
  - `rule` TR-7.4：`git diff --check` 通过（忽略既有无关改动时需只检查本任务文件），无调试临时代码、无关文件或 Git commit。
- **Notes**: 不用 `git stash`、`git checkout --` 或清理 target 来“消除”并行 WIP；需要隔离编译时优先使用独立临时目录或仅指定本任务测试。

## Task 8: 回写设计、运维说明与计划状态

- **Status**: `completed`
- **Completion Evidence**:
  - 2026-12-22：复核并更新 generic-item、reliable-delivery、GM 使用说明、schema 索引、GM README、计划总表与本任务状态；补齐真库迁移/JDBC、mainserver 单模块及 `-am` 聚合、真实页面派发 E2E 证据，并将外部集成测试参数盘点独立登记为待办。
- **Priority**: high
- **Depends On**: Task 7
- **Description**:
  - 在 `generic-item-system-2026-11-24.md` 更新 ITEM02/03/04 与 §7 验收表：提前判重、路径固定、预览/二次确认的完成状态；明确不做 GM 兑换、批次、独立审批和持久化修订。
  - 在 `reliable-delivery-design-2026-11-24.md` 更新 §2/§3.2/§4：同步确认只是交互方式，`COMMITTED` 的缓存/邮件口径，重放优先与路径固定；保留余额→命令记录崩溃窗口及 2026-12-11 人工兜底裁决。
  - 必要时更新 `storage-modes.md` 与 `user-guide.md` 中 GM 发放操作、stale/unknown/mailed 处理和预览 TTL；`database-schema.md` 已在 Task 7 更新则核对一致性。
  - 更新 `archive/history/plan-status.md` 顶部“最后核对”和 generic-item、reliable-delivery 两行，写明 2026-12-13 完成内容、测试数量/0 失败/跳过、证据路径、未做事项与下一步；若发现文档不一致，登记到第三节。
- **Acceptance Criteria Addressed**: AC-8, AC-9
- **Test Requirements**:
  - `rule` TR-8.1：两份设计、schema/使用说明和状态表对“已完成/未完成/保留风险”的描述一致；状态表含完成日期、验收证据和明确下一步。
  - `rubric` TR-8.2：文档可维护性；scale 1-5；1 = 只追加聊天式记录或复制大段设计；3 = 状态正确但历史横幅与当前行为难对照；5 = 当前结论集中醒目、历史内容保留且有指引，状态表只记状态不复制设计；阈值 >= 4；证据为最终文档 diff。
- **Notes**: 不新建重复设计文档；本轮 spec/tasks 仅作为 `.trae/specs` 下的实施与验收记录。
