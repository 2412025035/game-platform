# platform_pay 库表（`14-platform_pay.schema.sql`）

> **来源（2026-12-29 补入）**：本库此前不在 `database-schema.md` 清单内；按 `db/schema/14-platform_pay.schema.sql` 的头部说明与表注释补为 §4.6p。
> 入口见 `docs/reference/database-schema.md`。**归属**：对外支付入口进程 `paymentserver` 独占（持密钥与证书）；其他进程不直连写。告警与 runbook 见 `docs/reference/payment-alert-rules.md`；设计见 `archive/plans/done/payment-callback-plan.md`。

### 4.6p `platform_pay`（支付订单账本 + 回调审计；2026-12-29 补入清单）

| 表 | 用途 | 谁在用 |
|---|---|---|
| `pay_order` | 支付订单账本 + 发货 outbox：一行一单；状态 `State` = CREATED / DELIVERING / DELIVERED / REJECTED / UNKNOWN / REFUNDING / REFUNDED，每次迁移用条件 UPDATE（CAS）；`DeliverCommandId` 建单时冻结（`pay:<OrderId>[:<步骤>]`），重试必须复用；`DeliverVia` = INVENTORY / MAIL、`ItemsText`、`PayloadDigest` 均冻结；唯一键 `OrderId`、`Uk_ThirdOrder`(ThirdOrderId) | `paymentserver`（收回调 → 验签 → 幂等落账 → 投递发货命令 → 对账）；发货由 `mainserver` 经 `user.pay.deliver` 在用户 lane 执行 |
| `pay_callback_log` | 回调审计：每次回调一行，只增不改；只留收到过、验签结果（`SignOk`）、结论（`Outcome` = ACCEPTED / DUPLICATE / BAD_SIGN / BAD_AMOUNT / BAD_PAYLOAD / …）与报文摘要（`BodyDigest`），**不存原文**；`SignOk=0` 也记（连续 BAD_SIGN 是伪造/配置错误信号） | `paymentserver` 的 `JdbcPayCallbackLogStore`（写失败只告警，不影响回调结论） |

约束（写错会丢钱或重复发货）：

- `pay_order` 同时是**发货 outbox**：回调事务只写这张表，后台 worker 读它推进；不引消息中间件（换 MQ 也不能替代业务幂等）。
- 并发重复回调靠 **INSERT 撞唯一键**识别，不靠先查后插。
- 金额一律「分」（BIGINT），时间一律 BIGINT 毫秒（与 `user_item` / `gm_audit_log` 同口径）。
- 回调审计不存原始报文：需要复现时由渠道凭 `ThirdOrderId` 重新查询。
