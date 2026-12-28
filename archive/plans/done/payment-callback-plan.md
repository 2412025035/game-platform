# 充值回调（payment）规划

编写日期：2026-12-11
修订：2026-12-14（具体化：模块、DDL、契约线格式、状态迁移 SQL、分阶段验收）
状态：规划草案，未实施；本文档不构成实施授权。
关联：`login-gateway-plan.md`（对外入口拆分）、`reliable-delivery-design-2026-11-24.md`（命令幂等与三态）、
`mail-delivery-design-2026-11-27.md`（邮件通道）、`cross-server-sharding-design-2026-12-07.md`（权限隔离）。

## 1. 结论

充值回调做成**独立的对外支付入口进程** `paymentserver`（与 `loginserver` 同型：Spring Boot 4.2 / JDK 25，
不继承父 pom），只负责：

> 收回调 → 验签 → 幂等落账 → 投递发货命令 → 对账 / 补偿

玩家资产（物品、邮件、余额）的变更**只**由 `mainserver`（用户所有者）在用户 lane 上执行。
不放在登录网关，也不沿用参考实现的「写流水后 RMI 通知游戏服直接发货」。

## 2. 现状与依据

### 2.1 参考实现的问题（`server` 下的参考登录服）

`SdkPayController.callBackPost`（参考登录服的 `controller/SdkPayController.java:57-81`）：

```java
String verifySign = generateSign(sdkPayReq);
/*  if (!RSAUtils.verify(verifySign, sdkPayReq.getSign(), envConf.getAppRSAPubKey(), "UTF-8")) {
        log.error(...); return "FAIL";  } */
RechargeDao.instance.insertRechargeData(...);
PayRMIService payRMIService = PayRmiClient.instance.getPayRMIService(sdkPayReq.getServerId());
payRMIService.payNotify(roleId);
```

- **验签被注释掉**（`:66-70`）：任何人可伪造回调。
- **先落账再通知，通知是即发即忘**：通知丢失 → 玩家不到账；重复通知 → 可能重复发货；没有订单状态机。
- 回调、账本、发货、统计全部挤在登录进程里。

### 2.2 game-platform 已有的正确机制（本次直接复用）

| 机制 | 代码事实 | 支付侧怎么用 |
|---|---|---|
| 命令身份由调用方生成、服务端只判重不改写 | `server-rpc/.../useritem/ItemGrantRequest.java:8-11` | `commandId = "pay:" + OrderId`，重试永远复用 |
| 三态应答 `COMMITTED` / `REJECTED` / `UNKNOWN` | `ItemGrantReply.java:29-49` | 订单状态机直接映射这三种结论 |
| 同键不同内容必须拒绝 | `reliable-delivery-design-2026-11-24.md` §2；`RequestIdDedup.begin(requestId, 指纹)` | 契约带 `payloadDigest`，接收方比对 |
| 持久去重 | `user_item_command`（物品命令）、`user_mail.Uk_User_SourceCmd`（邮件） | 发货两种通道都已有持久幂等 |
| 有类型契约 + 手写 codec | `@PeerContract`、`PeerBindings`、`MailDeliverCodec`（版本字节 + 长度上限 + 尾部校验） | 新契约照抄这套形状 |
| 权限隔离 | `cross-server-sharding-design-2026-12-07.md`：跨服不得配置 `user_z*` 写账号 | `paymentserver` 不配置玩家分片库 |
| 支付属于 `CRITICAL` lane | `actor-lane-and-scope-refactor-2026-12-09.md:329` | 发货交给用户 lane 串行执行 |

## 3. 职责划分

| 职责 | 归属 | 说明 |
|---|---|---|
| 接收渠道回调、验签、重放窗口、来源限流 | `paymentserver` | 公网入口；密钥与证书只在它手里 |
| 订单账本（落账、去重、状态机） | `paymentserver`（`platform_pay` 库） | 唯一键 `OrderId`（主键）与 `ThirdOrderId`（渠道订单号） |
| 发货（改玩家资产） | `mainserver` 用户 lane | 唯一状态所有者，经 `server-rpc` 契约调用 |
| 对账 / 补偿 / 重放 | `paymentserver` 定时任务 | 未定案订单按原 `commandId` 重查，不换 id |
| 支付渠道配置、商品定义 | 资源库 / 配置表 | 登录、游戏服、支付进程共享只读定义 |

## 4. 模块与依赖（P1 落地时的形状）

新建 `game-platform/paymentserver`，`pom.xml` 与 `loginserver/pom.xml` 同型：

```
paymentserver（对外 HTTP + 支付回调，Spring Boot 4.2，JDK 25，不继承父 pom）
 ├─ misc          ：ItemChangeReason、MailAttachments 等共享常量（只读）
 ├─ server-rpc    ：user.pay.deliver 契约 + 互调客户端
 ├─ rpc-core      ：gRPC 客户端底座
 ├─ data-support  ：JDBC（只连 platform_pay）+ 连接池
 └─ 不依赖 mainserver（不得引用 User / Session / 单例实现类）
```

- 父 `pom.xml` 的 `<modules>` 加入 `paymentserver`（与 `loginserver` 相邻）。
- JDBC 驱动用 MariaDB Connector/J（LGPL-2.1，与 `loginserver` 一致）；不得引入 GPL-2.0 构件。
- 包结构：

```
com.zyd.game.paymentserver
 ├─ PayApplication                    启动类
 ├─ api/           PayCallbackController、CallbackRequestSizeFilter、ApiExceptionHandler
 ├─ channel/       PayChannelVerifier（接口）、<Channel>Verifier、ChannelSignatures
 ├─ order/         PayOrder、PayOrderState、PayOrderService、JdbcPayOrderStore
 ├─ deliver/       DeliveryWorker、PayDeliverClient（远端 stub）、DeliveryPump
 ├─ reconcile/     PayReconcileJob
 ├─ audit/         PayCallbackLogStore、Redaction
 └─ config/        PayProperties、PayCoreConfig
```

与 `loginserver` 的边界相同：**网关/支付进程不直接持有玩家库写权限**。

## 5. 数据模型

DDL 落 `db/schema/14-platform_pay.schema.sql`（序号接在 `13-platform_gm` 之后），
`db/schema/00-server.create-databases.sql` 加建库语句：

```sql
CREATE DATABASE IF NOT EXISTS `platform_pay`
  DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_bin;
```

表名全小写、列名驼峰（`db/README.md` 的强制规则）。结构同步写进 `docs/reference/database-schema.md`。

### 5.1 `pay_order`（订单账本 + 发货 outbox）

```
pay_order
  OrderId            VARCHAR(64)   PK             -- 我方订单号；同时是发货 commandId 的来源
  ThirdOrderId       VARCHAR(128)  NULL UNIQUE    -- 渠道订单号（防渠道重复推送；未支付前可为 NULL）
  AccountId          BIGINT        NULL           -- 下单时已知则填，回调时补
  UserId             BIGINT        NOT NULL
  ZoneId             INT           NOT NULL
  ProductId          VARCHAR(64)   NOT NULL
  AmountCent         BIGINT        NOT NULL       -- 分；整型，不出现浮点
  Currency           VARCHAR(8)    NOT NULL       -- CNY …
  Channel            VARCHAR(32)   NOT NULL
  DeliverVia         VARCHAR(16)   NOT NULL       -- INVENTORY / MAIL，下单时按商品定义冻结
  ItemsText          TEXT          NOT NULL       -- 规范化附件（与 MailAttachments 同格式），下单时冻结
  PayloadDigest      CHAR(64)      NOT NULL       -- sha256(规范化发货载荷)，同键不同内容据此拒绝
  State              VARCHAR(16)   NOT NULL       -- 见 5.3
  DeliverCommandId   VARCHAR(64)   NOT NULL       -- = pay:<OrderId>，建单时写死
  PaidTimeMs         BIGINT        NULL
  ChannelAckAtMs     BIGINT        NULL           -- 已回渠道成功的时刻
  DeliverTimeMs      BIGINT        NULL
  LastRetryTimeMs    BIGINT        NULL
  RetryCount         INT           NOT NULL DEFAULT 0
  ResultCode         VARCHAR(32)   NULL
  ResultDetail       VARCHAR(512)  NULL
  CreatedAtMs        BIGINT        NOT NULL
  UpdatedAtMs        BIGINT        NOT NULL
  KEY Idx_State_Retry (State, LastRetryTimeMs)
```

`pay_order` 同时是 **outbox**：回调事务只写这张表，发货由后台 worker 读它推进。
不引入消息中间件 —— 当前规模下「数据库轮询 + 进程内唤醒」足够，且换 MQ 也不能替代业务幂等。

### 5.2 `pay_callback_log`（每次回调一行，只增不改）

```
pay_callback_log
  Id             BIGINT AUTO_INCREMENT PK
  Channel        VARCHAR(32)   NOT NULL
  OrderId        VARCHAR(64)   NULL
  ThirdOrderId   VARCHAR(128)  NULL
  SignOk         TINYINT(1)    NOT NULL
  Outcome        VARCHAR(24)   NOT NULL   -- ACCEPTED / DUPLICATE / BAD_SIGN / BAD_AMOUNT / BAD_PAYLOAD / REJECTED
  BodyDigest     CHAR(64)      NOT NULL   -- 原文摘要；原文不存
  ClientIp       VARCHAR(64)   NOT NULL
  ReceivedAtMs   BIGINT        NOT NULL
  KEY Idx_Order (OrderId)
  KEY Idx_Time (ReceivedAtMs)
```

原始报文**不落库、不打印**：审计只需要「收到过、签名结果、结论、摘要」。
需要复现时由渠道凭 `ThirdOrderId` 重新查询。

### 5.3 状态机

| State | 含义 | 允许动作 |
|---|---|---|
| `CREATED` | 已落账，未发货 | 投递发货 |
| `DELIVERING` | 已投递，等待应答 | 超时转 `UNKNOWN` |
| `DELIVERED` | 游戏服已返回发货成功定案（含幂等重放；在线库存为内存口径，不代表已刷库） | 归档 |
| `REJECTED` | 发货被明确拒绝 | 告警，人工处理，不自动重试 |
| `UNKNOWN` | 超时 / 断连，结果未确认 | **按原 commandId 重查**，不重发新命令 |
| `REFUNDING` / `REFUNDED` | 补偿路径 | 只由人工或对账任务推进 |

所有迁移都是**条件 UPDATE（CAS）**，不读后写：

```sql
-- 领取发货权
UPDATE pay_order SET State='DELIVERING', LastRetryTimeMs=?, RetryCount=RetryCount+1
 WHERE OrderId=? AND State IN ('CREATED','UNKNOWN');
-- 定案
UPDATE pay_order SET State='DELIVERED', DeliverTimeMs=?, ResultCode=?, UpdatedAtMs=?
 WHERE OrderId=? AND State='DELIVERING';
```

影响行数为 0 = 别人已经推进过，本 worker 直接放弃这次尝试。

> 只允许「落账」先于「发货」，但**不得**把「落账」当作「已发货」回复渠道；
> 对渠道的 `SUCCESS` 只表示「订单已持久化」。

## 6. 回调流程

HTTP 入口：`POST /pay/callback/{channel}`（每渠道一个 Controller 方法或一个多态 verifier）。
请求体上限 16 KB（`CallbackRequestSizeFilter`）。

```
渠道 ──POST──▶ PayCallbackController
 1. 限流（按 IP + 渠道）→ 429
 2. 读原始字节 → 验签（常量时间比较；失败 → 401，只写 pay_callback_log，不碰 pay_order）
 3. 时间戳 / 重放窗口校验（默认 ±5 分钟，`pay.channels.<c>.replayWindowSeconds`）
 4. 解析为规范字段（orderId、thirdOrderId、amountCent、paidTimeMs、status）
    ├─ 金额与下单记录不一致 → BAD_AMOUNT：告警，不改订单
    └─ 状态不是「支付成功」→ 记录后按渠道协议回成功（避免渠道无限重推）
 5. 按 ThirdOrderId / OrderId 查重：
    ├─ 已存在 → pay_callback_log 记 DUPLICATE，直接回渠道成功
    └─ 不存在 → INSERT pay_order（State=CREATED）
         唯一键冲突 = 并发重复推送 → 按已存在处理，回成功
 6. 回渠道成功（格式按渠道：SUCCESS / OK / {"code":0}）
 7. 唤醒 DeliveryPump（进程内）；失败也无妨，轮询兜底
```

**顺序纪律**：落账 → 回渠道 → 发货。反过来会出现「渠道认为成功、订单却没落库」的资损。
第 6 步之后任何失败都只影响发货延迟，不影响对账（`pay_order` 里已有 `CREATED` 行）。

## 7. 内部契约（`server-rpc` 新增）

> **2026-12-14 进展**：契约与 codec 已落地（`PayDeliverCodecTest` 11 条通过）；接收方
> `mainserver` 的 `PeerPayDeliverOperation` 已实施（`PeerPayDeliverOperationTest` 11 条通过）；
> `paymentserver` 模块见 §8/§11。

包：`server-rpc/src/main/java/com/zyd/game/rpc/userpay/`，文件与 `usermail` 一一对应：

| 文件 | 内容 |
|---|---|
| `UserPayContract.java` | `@PeerContract("user.pay")`，唯一方法 `PayDeliverReply deliver(PayDeliverRequest request)` |
| `PayDeliverRequest.java` | 请求 record（带构造期校验） |
| `PayDeliverReply.java` | 三态应答 + `resultCode` + `message` |
| `PayDeliverCodec.java` | 手写二进制 codec（版本字节、长度上限、尾部字节校验） |
| `PayWire.java` | 长度前缀字符串与上限常量 |
| `PayPayloads.java` | 发货载荷的规范化与 sha256 摘要（<b>两侧共用一份</b>，避免各写一份导致摘要永远对不上） |
| `UserPayCalls.java` | `METHOD_DELIVER = "deliver"`、`OPERATION = PeerContracts.operationOf(...)`、`codecs()` |

操作名：`user.pay.deliver`（`UserPayCalls.OPERATION`，由 `PeerContracts.operationOf` 推导）。

### 7.1 线格式（版本 2）

```
请求： [byte ver=2][str commandId][str orderId][long userId][int zoneId][str productId]
        [long amountCent][str channel][long paidTimeMs][str deliverVia][str itemsText][str payloadDigest]
应答： [byte ver=2][str commandId][str outcome][str resultCode][str message]
```

> **版本 2**（2026-12-14）：请求新增 `deliverVia`（`INVENTORY` / `MAIL`，建单时冻结）。
> 两端共用一个版本字节，必须同时上线。

上限（`PayWire`）：`commandId` 64、`orderId` 64、`productId` 64、`channel` 32、`deliverVia` 16、
`itemsText` 16 384、`payloadDigest` 64、`resultCode` 32、`message` 512 字节。

`payloadDigest` 的规范化只有一份实现（`PayPayloads`，两侧共用）：`pay-v1` 版本前缀 +
固定字段顺序的 `key=value` 行。摘要不一致时接收方回 `REJECTED / PAYLOAD_MISMATCH`，不执行。

`outcome` 取值与 `ItemGrantReply` 完全一致：`COMMITTED` / `REJECTED` / `UNKNOWN`；
`COMMITTED` 是游戏服成功定案（含幂等重放），在线库存为内存口径、不代表已刷库，
不等于库存与命令记录已共同持久化提交；`UNKNOWN` 不由服务端正常路径产生，
由调用方在超时/断连分支自己记。

### 7.2 身份与幂等规则

- `commandId = "pay:" + OrderId`，一单一条命令；订单拆分多个发货步骤时用 `pay:<OrderId>:<step>`，
  步骤号写进 `pay_order.DeliverCommandId` 并在建单时冻结。
- 同键不同内容：`mainserver` 必须比对 `payloadDigest` 与已存命令记录的摘要，
  不一致回 `REJECTED / COMMAND_ID_CONFLICT`，**不执行**。
- 不允许对账任务换一个新的 `commandId` 绕过判重（`reliable-delivery-design` §2）。

## 8. `mainserver` 侧执行

新增 `mainserver/src/main/java/com/zyd/game/gameserver/user/pay/`：

```
PeerPayDeliverOperation   -- 入站处理器，登记到 PeerExtension（PeerService 启动之前）
PayDelivery               -- 真正落地：按 DeliverVia 走物品或邮件
```

登记点与现有操作一致（`PeerExtension` 里 `PeerMailDeliverOperation.register(...)` 旁边），
并用 `TokenGuard` 加口令（能凭空造资产的操作必须配 token）。

处理流程：

1. 校验请求形态（`commandId` 非空、`userId > 0`、`amountCent > 0`、`itemsText` 可解析）。
2. 校验 `payloadDigest` 与规范化载荷一致。
3. `UserItemWriteGate.call(userId, ...)` 串行化（在线 Actor / 离线按 userId 加锁）。
4. 按 `pay_order.DeliverVia` 冻结值执行，**重试时不得改变通道**：
   - `INVENTORY`：`UserItemService.grant`，`commandId` 同上，`reason` 用新增常量
     `ItemChangeReason.PAYMENT`（只增不改）。
   - `MAIL`：`MailboxService.deliver`，`sourceCommandId = commandId`（`Uk_User_SourceCmd` 判重）。
5. 把结果翻成三态：
   - 成功或幂等命中 → `COMMITTED`（附 `resultCode = OK / DUPLICATE`）；
   - 定义不存在、上限、邮箱停用 → `REJECTED`（附原因，不自动重试）；
   - 写闸门超时 / 存储异常 → 抛给框架（`FAILED`），调用方记 `UNKNOWN` 并按原 id 重查。

为什么不直接复用 `user.item.grant`：支付要绑定订单、金额、渠道与支付时间，并要有独立的审计口径；
复用 GM 发放会让「玩家充值」和「管理员发放」在流水里无法区分，也无法拒绝「同订单换内容」。

## 9. 对账与补偿

`PayReconcileJob`（默认每 60 秒，`pay.reconcile.intervalMs`）：

```
扫描 State IN ('CREATED','UNKNOWN') AND (LastRetryTimeMs IS NULL OR now - LastRetryTimeMs > backoff)
  ├─ 先用原 commandId 查询权威结果（契约 GET 语义，或本地 user_pay_command 记录）
  ├─ 已成功定案 → DELIVERED
  ├─ 明确拒绝 → REJECTED + 告警
  └─ 仍未知 → 指数退避重投（上限 N 次后转人工，State 不变，只堆 RetryCount）
```

- 渠道对账文件（如有）：以渠道流水为准，只做「补发货 / 标记退款」，**不直接改余额**。
- 退款：只能通过反向命令（`user.pay.refund` 或补偿邮件），不得直接改库
  （同 `reliable-delivery-design` §3.2.4 的反向补偿原则）。
- `DELIVERED` 但 `ChannelAckAtMs` 为空（回渠道失败）：不回滚订单，由渠道重推命中 `DUPLICATE`。

## 10. 安全要求

1. 验签强制，不可注释；密钥只从环境变量或资源库读取，不落仓库。
2. 回调接口限流、来源 IP 白名单（渠道提供时）、按 `ThirdOrderId` 幂等。
3. 日志脱敏：不打印完整回调报文、签名、证件号、token；只记摘要与字段类型/长度。
4. `paymentserver` 不得配置 `user_z*` 分片库写账号。
5. 金额使用「分」（整型），不出现浮点。
6. 时间戳重放窗口 + 渠道订单号唯一键，两者都要有。

## 11. 分阶段计划

| 阶段 | 内容 | 交付物 | 验收判据 |
|---|---|---|---|
| P0 设计 | 冻结订单状态机、`user.pay.deliver` 契约、commandId 规则、通道冻结规则 | 本文档定稿 | 与 `reliable-delivery-design` 的三态语义逐条对照 |
| P1 骨架 | `paymentserver` 模块 + 回调入口 + 验签 + 大小限制 + 限流 | `pom.xml`、`PayApplication`、`PayCallbackController`、`ChannelVerifier` | `mvn -o -pl paymentserver test` 通过；伪造签名 401 且 `pay_order` 无行 |
| P2 落账 | `14-platform_pay.schema.sql`、`pay_order` / `pay_callback_log`、唯一键去重、回渠道成功 | DDL + `JdbcPayOrderStore` + 真实库用例 | 同一回调 10 次只落一行、渠道每次都收到成功 |
| P3 发货 | `server-rpc` 契约 + codec + `mainserver` 的 `PeerPayDeliverOperation` + 写闸门 | 第 7、8 节的类 | 同一订单多次投递只发一次货（物品/邮件各一例） |
| P4 对账 | 后台 worker、未定案扫描、按原 id 重查、退避、告警 | `DeliveryPump`、`PayReconcileJob` | 模拟游戏服不可用后能补齐；模拟成功但应答丢失不重复发货 |
| P5 收尾 | 脱敏审计、监控指标、部署件（`bin/pay.*`、`conf/application.yml.example`） | assembly + 指标 | 资损路径全部有指标与告警 |

**P4 落地记录（2026-12-14）**：`DeliveryWorker` 改为逐单指数退避（`base × 2^(n-1)`，上限 24h），
达到 `maxAttempts` 后停止自动投递、保持 `UNKNOWN` 等人工；`PayMetrics`（Micrometer）记录
`pay_deliver_total{outcome,result}`、`pay_deliver_exhausted_total` 与 `pay_order_{created,unknown,rejected}`
积压 Gauge（`PayReconcileJob` 每轮刷新）；`DeliveryWorkerTest` 6 条覆盖端到端闭环、
重复回调、成功但应答丢失只发一次货、明确拒绝为终态、逐单退避、重试用尽转人工。

**P5 落地记录（2026-12-14）**：指标经 `micrometer-registry-prometheus` 从 `/actuator/prometheus` 输出；
告警规则与 runbook 见 `docs/reference/payment-alert-rules.md`（未发货积压、未定案堆积、转人工、明确拒绝、
同键冲突、传输失败）；脱敏核对：日志只打 `token=required|none`、审计只存报文 sha256（原文不入库），
`PeerExtension`/`PeerPayDeliverOperation` 均不打印 token 或完整报文；`PayMetricsTest` 4 条守卫计数与
Gauge 刷新口径。真实库用例 `JdbcPayOrderStoreDbTest` 改为默认读仓库里现成的 gm 配置
（`-Dplatform.db.properties` → `-Dplatform.db.config` → 默认 `gm/src/main/resources/application.yml`），
在 `platform_test_pay` 里执行 `14-platform_pay.schema.sql` 后增删行，不碰 `platform_pay`。
阈值是起点，需按线上量调。

每阶段结束更新 `archive/history/plan-status.md` 对应行（当前 P1/P2 骨架与落账已落地，见该表）。

建议的测试落点：

- `paymentserver/src/test/java/.../PayCallbackControllerTest`（伪造签名、重放、金额不符、重复推送）；
- `paymentserver/src/test/java/.../JdbcPayOrderStoreTest`（真实库，夹具 `db/test-fixtures/98-platform_test_pay.fixture.sql`，缺省跳过）；
- `server-rpc/src/test/java/.../PayDeliverCodecTest`（往返、截断、超长、尾部多余字节）；
- `mainserver/src/test/java/.../PeerPayDeliverOperationTest`（三态映射、同键不同内容拒绝、通道冻结）。

## 12. 验收用例（必须）

1. 同一 `orderId` 回调 10 次 → 只发一次货，余额只加一次，渠道 10 次都收到成功。
2. 伪造签名 → 拒绝，不落 `pay_order`（只落 `pay_callback_log`）。
3. 发货时游戏服不可用 → 订单停在 `UNKNOWN`，对账恢复后最终到账。
4. 发货成功但回调进程在应答前崩溃 → 重试命中判重，不重复发货。
5. 同一 `commandId`、不同金额 / 不同 `itemsText` → `REJECTED / COMMAND_ID_CONFLICT`，不执行。
6. `DeliverVia=MAIL` 的订单在重试时不得改走 `INVENTORY`（反之亦然）。
7. 每个订单最终状态可从 `pay_order` 一行查到，且每次回调都能从 `pay_callback_log` 还原结论。
8. 渠道重复推送同一个 `ThirdOrderId` 但 `OrderId` 不同 → 拒绝并告警（渠道侧异常）。

## 13. 待决问题

1. 订单先由游戏服/登录服创建、支付进程只做回调，还是支付进程也能建单？
   **建议**：第一版只做回调建单（`OrderId` 由渠道带回），避免多一个下单入口。
2. `platform_pay` 独立库还是资源库中的独立表组？
   **建议**：独立库（密钥、保留期、备份粒度都不同，且便于只给支付进程授权）。
3. 商品定义与发货物从哪里读（配置表 vs 资源库）？
   **建议**：配置表（`platform_config`），下单/回调时都读同一版本并把结果冻结进 `pay_order`。
4. 是否需要退款 / 客服补偿的审批流（可复用 GM 的受理模型 `gm_item_command`）？
   **建议**：第一版只做人工 + 反向命令，不做审批流。
5. 支付渠道先接哪一家？
   **建议**：先接一家，把 verifier 做成接口，第二家只加实现。
6. 第一阶段是否允许并入登录网关部署？
   **建议**：不允许。若被迫合并，必须独立 Controller、独立密钥、独立限流，并登记拆分时间点。
