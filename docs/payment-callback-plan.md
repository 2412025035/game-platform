# 充值回调（payment）规划

编写日期：2026-12-11
状态：规划草案，未实施；本文档不构成实施授权。
关联：`login-gateway-plan.md`（对外入口拆分）、`reliable-delivery-design-2026-11-24.md`（命令幂等与三态）。

## 1. 结论

充值回调做成**独立的对外支付入口进程**（暂名 `payment`），只负责
「收回调 → 验签 → 幂等落账 → 投递发货命令 → 对账」；
玩家资产（物品、邮件、余额）的变更**只**由 `mainserver`（用户所有者）在用户 lane 上执行。

不放在登录网关，也不沿用参考实现的「写流水后 RMI 通知游戏服直接发货」。

## 2. 现状与依据

### 2.1 参考实现的问题（`server` 下的参考登录服）

`SdkPayController.callBackPost`（`server` 下参考登录服的 `controller/SdkPayController.java:57-81`）：

```java
String verifySign = generateSign(sdkPayReq);
/*  if (!RSAUtils.verify(verifySign, sdkPayReq.getSign(), envConf.getAppRSAPubKey(), "UTF-8")) {
        log.error(...); return "FAIL";  } */
RechargeDao.instance.insertRechargeData(...);
PayRMIService payRMIService = PayRmiClient.instance.getPayRMIService(sdkPayReq.getServerId());
payRMIService.payNotify(roleId);
```

- **验签被注释掉**（`:66-70`）：任何人可伪造回调。
- **先落账再通知，通知是即发即忘**（RMI `payNotify(userId)`，`PayRMIService.java`）：
  通知丢失 → 玩家不到账；重复通知 → 可能重复发货；没有订单状态机。
- 回调、账本、发货、统计全部挤在登录进程里。

### 2.2 game-platform 已有的正确机制

- 命令身份：`commandId` 由调用方生成，服务端只判重不改写（`ItemGrantRequest.java:8-11`）。
- 三态应答：`COMMITTED` / `REJECTED` / `UNKNOWN`；未定案时**按原 commandId 重查**，
  不换 id 重发（`ItemGrantReply.java`、`reliable-delivery-design-2026-11-24.md` §2）。
- 幂等键要绑定命名空间、调用方、操作、目标与载荷摘要；同键不同内容直接拒绝
  （`reliable-delivery-design-2026-11-24.md` §2）。
- 持久去重：`RequestIdDedup`（入站 peer 调用）、`user_item_command`（物品命令判重）。
- lane 分级中「支付」属于 `CRITICAL` 的典型成员
  （`actor-lane-and-scope-refactor-2026-12-09.md:329`）。
- 权限隔离先例：跨服不得配置 `user_z*` 写账号
  （`cross-server-sharding-design-2026-12-07.md`）。

## 3. 职责划分

| 职责 | 归属 | 说明 |
|---|---|---|
| 接收渠道回调、验签、来源限流 | `payment` 进程 | 公网入口、密钥与证书只在它手里 |
| 订单账本（落账、去重、状态机） | `payment`（独立库或独立表组） | 唯一键 `orderId`（`thirdOrderId` 亦唯一） |
| 发货（改玩家资产） | `mainserver` 用户 lane | 唯一状态所有者，经 `server-rpc` 契约调用 |
| 对账 / 补偿 / 重放 | `payment` 定时任务 | 未定案订单按原 commandId 重查 |
| 支付渠道配置、商品定义 | 资源库 / 配置表 | 与登录、游戏服共享只读定义 |

## 4. 数据模型（草案）

```
pay_order
  OrderId          VARCHAR   PK              -- 我方订单号，同时作为 commandId
  ThirdOrderId     VARCHAR   UNIQUE          -- 渠道订单号（防渠道重复推送）
  AccountId        BIGINT
  UserId           BIGINT
  ZoneId           INT
  ProductId        VARCHAR
  AmountCent       BIGINT
  Channel          VARCHAR
  State            TINYINT                   -- 见下表
  DeliverCommandId VARCHAR                   -- 发货命令身份（默认 = OrderId / 步骤序号）
  CreateTime       DATETIME
  PaidTime         DATETIME
  DeliverTime      DATETIME
  LastRetryTime    DATETIME
  RetryCount       INT
  RawCallback      MEDIUMTEXT                -- 原始回调报文（审计，脱敏）
```

状态机：

| State | 含义 | 允许动作 |
|---|---|---|
| `CREATED` | 已落账，未发货 | 投递发货 |
| `DELIVERED` | 发货已提交 | 归档 |
| `REJECTED` | 发货被明确拒绝（定义不存在等） | 告警，人工处理 |
| `UNKNOWN` | 超时 / 断连，结果未确认 | **按原 commandId 重查**，不重发新命令 |
| `REFUNDING` / `REFUNDED` | 补偿路径 | 只由人工或对账任务推进 |

> 只允许「落账」先于「发货」，但**不得**把「落账」当作「已发货」回复渠道；
> 对渠道的 `SUCCESS` 只表示「订单已持久化」。

## 5. 回调流程

```
渠道 ──POST /pay/callback/{env}──▶ payment
  1. 验签（必须真的验；失败 401，不落账）
  2. 按 ThirdOrderId / OrderId 查重
     ├─ 已存在且已终态 → 直接回成功（不重复发货）
     └─ 不存在 → 插入 pay_order（唯一键冲突 = 并发重复，回成功）
  3. 回渠道成功（订单已持久化）
  4. 异步投递发货（server-rpc → mainserver 用户 lane）
       commandId = pay_order.DeliverCommandId
       应答 COMMITTED → DELIVERED
       应答 REJECTED  → REJECTED + 告警
       UNKNOWN/超时   → UNKNOWN，交给对账
```

**顺序纪律**：落账 → 回渠道 → 发货。反过来会出现「渠道认为成功，订单却没落库」的资损。

## 6. 内部契约（`server-rpc` 新增）

建议 `@PeerContract("user.pay")` + `deliver`，操作名 `user.pay.deliver`（命名沿用
`user.item.grant` 的推导方式，见 `UserItemCalls.java:23-25`）：

```java
// 请求
commandId   : String   // = OrderId（或 OrderId/步骤）
orderId     : String
userId      : long
productId   : String
amountCent  : long
channel     : String
paidTimeMs  : long
// 应答
commandId   : String
outcome     : COMMITTED | REJECTED | UNKNOWN
resultCode  : String
message     : String
```

实现建议：`mainserver` 收到后**不在 gRPC IO 线程改内存**，交给该用户的 lane 串行执行，
内部落成一条物品/邮件命令（复用 `user.item.grant` 的幂等机制，或走邮件投递，
见 `mail-delivery-design-2026-11-27.md`）。命令身份必须与订单绑定，
**不能换 commandId 绕过重复发放检查**（`reliable-delivery-design-2026-11-24.md` §2）。

## 7. 对账与补偿

- 每 N 分钟扫描 `State IN (CREATED, UNKNOWN)` 且 `LastRetryTime` 超阈值的订单：
  - 先用原 `commandId` 查询权威结果（`GET` 语义契约或本地命令记录）；
  - 已提交 → 置 `DELIVERED`；明确拒绝 → 置 `REJECTED` 并告警；
  - 仍未知 → 指数退避重试，超过上限转人工。
- 渠道对账文件（如有）：以渠道流水为准，只做「补发货 / 标记退款」，不直接改余额。
- 退款：只能通过反向命令（`user.pay.refund` 或邮件），不得直接改库
  （同 `reliable-delivery-design-2026-11-24.md` §3.2.4 的反向补偿原则）。

## 8. 安全要求

1. 验签强制，不可注释；密钥只从环境变量或资源库读取，不落仓库。
2. 回调接口限流、来源 IP 白名单（如渠道提供）、幂等。
3. 日志脱敏：不打印完整回调报文、签名、身份证、token。
4. `payment` 进程不得配置 `user_z*` 分片库写账号。
5. 金额使用「分」（整型），不出现浮点。

## 9. 分阶段计划

| 阶段 | 内容 | 验收判据 |
|---|---|---|
| P0 设计 | 冻结订单状态机、`user.pay.deliver` 契约、commandId 规则 | 与 `reliable-delivery-design` 的三态语义逐条对照 |
| P1 骨架 | 新建 `payment` 模块（Spring Boot 4.2 / JDK 25），回调入口 + 验签 | 伪造签名被拒；无私有构件 |
| P2 落账 | `pay_order` 建表、唯一键去重、回渠道成功 | 同一回调 10 次只落一行 |
| P3 发货 | 契约 + `mainserver` 侧 lane 执行 | 同一订单多次投递只发一次货 |
| P4 对账 | 未定案扫描、按原 id 重查、告警 | 模拟发货失败后能补齐；模拟成功但应答丢失不重复发货 |
| P5 收尾 | 限流、脱敏、监控指标 | 资损路径全部有指标与告警 |

## 10. 验收用例（必须）

1. 同一 `orderId` 回调 10 次 → 只发一次货，余额只加一次。
2. 伪造签名 → 拒绝，不落账。
3. 发货时游戏服不可用 → 订单停在 `UNKNOWN`，对账恢复后最终到账。
4. 发货成功但回调进程在应答前崩溃 → 重试命中唯一键，不重复发货。
5. 同一 `commandId`、不同金额 → 拒绝（同键不同内容）。
6. 每个订单最终状态可从账本一行查到。

## 11. 待决问题

1. 订单账本放独立库还是资源库中的独立表组（建议独立表组，权限隔离）。
2. 商品定义与发货物从哪里读（配置表 vs 资源库）。
3. 是否需要退款 / 客服补偿的审批流（可复用 GM 的受理模型）。
4. 支付渠道先接哪一家。
5. 第一阶段是否允许并入登录网关部署（若允许，必须独立 Controller、独立密钥、独立限流，并登记拆分时间点）。
