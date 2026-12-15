# 支付发货告警规则

指标由 `paymentserver` 的 `PayMetrics` 输出，经 `/actuator/prometheus` 抓取（见 `paymentserver/src/main/resources/application.yml` 的 `management.endpoints`）。
本文件是可粘贴进告警系统的规则源；阈值是起点，按实际量调。

## 为什么这几条

「钱收了、货没发」不会让进程报错：它表现为**不降的积压**与**停在未定案的订单**。日志只能事后翻，
所以每条资损路径都必须有一个可以设阈值的数字。

## 指标口径

| 指标 | 类型 | 含义 |
|---|---|---|
| `pay_deliver_total{outcome,result}` | Counter | 每次投递结论；`outcome` = `COMMITTED` / `REJECTED` / `UNKNOWN`，`result` = 业务结论码（`OK`、`DUPLICATE`、`COMMAND_ID_CONFLICT`、`TRANSPORT`、`FAILED`…） |
| `pay_deliver_exhausted_total` | Counter | 自动重试用尽、转人工的订单数 |
| `pay_order_created` | Gauge | 当前 `CREATED` 订单数（已落账未发货） |
| `pay_order_unknown` | Gauge | 当前 `UNKNOWN` 订单数（未定案） |
| `pay_order_rejected` | Gauge | 当前 `REJECTED` 订单数（需人工） |

## 规则

### 1. 有订单长时间未发货（最贵的一条）

积压不降，说明发货通路或对端有问题，钱已经收了。

```yaml
- alert: PayOrdersNotDelivered
  expr: pay_order_created > 100
  for: 15m
  severity: critical
  summary: "支付订单积压未发货（CREATED={{ $value }}）"
  runbook: "先看 pay_deliver_total{outcome=\"UNKNOWN\"} 的 result 分布；再确认 pay.deliver.peer 可连、游戏服 user.pay.deliver 已登记。"
```

### 2. 大量结果未定案

`UNKNOWN` 堆积说明对端不可达或应答持续丢失；此时**不要**换 commandId 重发。

```yaml
- alert: PayDeliveryUnknownPileup
  expr: pay_order_unknown > 50
  for: 30m
  severity: warning
  summary: "支付发货结果未定案堆积（UNKNOWN={{ $value }}）"
  runbook: "确认游戏服在线与互调 token 一致；恢复后对账会按原 commandId 重投，对端判重保证只发一次。"
```

### 3. 订单转人工（自动重试用尽）

每一单都是一笔可能已付款但未确认到账的资产，必须有人查。

```yaml
- alert: PayDeliveryExhausted
  expr: increase(pay_deliver_exhausted_total[10m]) > 0
  severity: critical
  summary: "支付订单自动重试用尽，转人工"
  runbook: "按订单号查 pay_order.State/RetryCount/ResultDetail；用原 DeliverCommandId 向游戏服查权威结果，不要新发 commandId。"
```

### 4. 明确拒绝

对端拒绝了发货（定义不存在、命令冲突、超限、邮箱不可用）：确定没执行，需修正后人工处理。

```yaml
- alert: PayDeliveryRejected
  expr: increase(pay_deliver_total{outcome="REJECTED"}[10m]) > 0
  for: 0m
  severity: warning
  summary: "支付发货被拒绝（result={{ $labels.result }}）"
  runbook: "REJECTED 不自动重试。按 result 修正（补物品定义 / 处理同键不同内容 / 提高上限 / 开通邮箱）后再人工重投。"
```

### 5. 同键不同内容（篡改或渠道异常）

```yaml
- alert: PayCommandIdConflict
  expr: increase(pay_deliver_total{result="COMMAND_ID_CONFLICT"}[1h]) > 0
  severity: critical
  summary: "支付命令同键不同内容"
  runbook: "禁止自动处理：核对 pay_order 的 PayloadDigest 与对端记录，确认是否渠道重推了不同内容。"
```

### 6. 传输层持续失败

```yaml
- alert: PayDeliveryTransportErrors
  expr: increase(pay_deliver_total{result="TRANSPORT"}[10m]) > 20
  severity: warning
  summary: "支付发货传输错误偏多"
  runbook: "查游戏服互调端口与网络；deadlineMs 是否过小（pay.deliver.deadlineMs）。"
```

## 接线注意

- 管理端口不要与回调端口一起暴露到公网；只让抓取方（Prometheus）在内网访问。
- `pay_deliver_total` 的 `result` 标签是有限枚举（业务结论码），不会有订单号，时间序列数可控。
- 告警阈值要与 `pay.reconcile.maxAttempts` 一起看：`maxAttempts` 越小，第 3 条越早触发。
