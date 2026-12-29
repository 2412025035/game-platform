# 跨服匹配压测报告（A6-4）

- 日期：2026-12-27（初测）；2026-12-28（P4/P6 完成后复跑）
- 用例：`crossserver/src/test/java/com/zyd/game/crossserver/match/CrossMatchLoadTest.java`
- 被测对象：`MatchUnit`（匹配裁决 / `match.found` 扇出）+ `RedisMatchQueueStore`（Lua 原子队列）+ `MatchJoinCodec` / `MatchFoundCodec`
- 关联规划：`archive/module-docs/crossserver/cross-server-matchmaking-audit-and-plans-2026-12.md` §11.2 A6-4

## 1. 场景与口径

| 项 | 取值 |
|---|---|
| 玩家数 | 1000（3 个区服：11 / 12 / 13，同属一组） |
| 房型 / 座位 | `doudizhu` / 3 人一桌 |
| 队列存储 | 真实 Redis（单节点，Docker `redis:5.0.5`，127.0.0.1:16379，db 0） |
| 队列键 | `match:<scope>:doudizhu:0`（`scope` 每轮随机 `load<hex>`，跑完清理，互不干扰） |
| 客户端并发 | 48 个客户端线程并发投递 `match.join` |
| 匹配单元执行模型 | 单 matcher 场景：单个串行执行器（`load-matcher-actor`），按生产上「分片 actor 串行处理单元请求」的模型投递 |
| 网关 | `RecordingGateway`（内存记录 `match.found`，不经过真实网络） |
| 指标 | `CrossServerMetrics` + `SimpleMeterRegistry` |

**测什么**：真 Redis ZSET 与 Lua 原子入队 / 整桌领取、真 `MatchUnit` 裁决、真协议编解码；
结果无丢、无重、无重复成桌，同组约束成立，指标计数一致。

**不测什么**：跨服 gRPC 网络往返（`CrossServerClient`）、多机带宽、长时间浸泡（soak）、
真实多进程下多 matcher 的 gRPC 转发开销。这些需要真多进程联调补测。

## 2. 运行方式

```bash
mvn -o -pl crossserver test -Dtest=CrossMatchLoadTest \
  -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=16379
```

缺 `-Dtest.redis.host` / `-Dtest.redis.port` 时整类跳过（`Assume`），不会假绿。

## 3. 结果（2026-12-27 实测，JDK 25 / Windows，单机）

### 3.1 单 matcher（1000 人，串行裁决）

```text
[load-test] scenario=single-matcher players=1000 matched=999 tables=333 queued=1
  joinHandler p50=163451us p95=220193us p99=265773us max=273544us
  | matchWait p50=1252ms p95=2333ms p99=2414ms max=2430ms
```

- 999 人成 333 桌，剩 1 人留在队列（`position > 0`）；总耗时（含 48 线程投递与 Redis 往返）约 5s 级。
- `joinHandler` 是在「串行 matcher actor」上从开始处理到返回的耗时，**包含在 actor 队列里排队的时间**：
  48 个客户端线程同时打进来、actor 单线程逐个处理，所以 p50 约 163ms 主要反映排队而不是单次裁决成本。
- `matchWait` 是匹配意图入队时刻到收到 `match.found` 的墙上时间：p50 ≈ 1.25s，p99 ≈ 2.41s，max ≈ 2.43s。
- 断言通过：每名玩家至多收到一次 `match.found`；每桌 3 名不同玩家且来自本组不同区服；已匹配集合与队列剩余集合不相交且并集为全体 1000 人；`position=0` 返回次数 333；指标 `crossserver.match.table=333`、`crossserver.match.join{result=matched}=333`、`crossserver.match.join{result=queued}=667`、`crossserver.match.wait` 计数 999。

### 3.2 双 matcher 共享同一队列（999 人，验证原子领取）

```text
[load-test] scenario=two-matchers players=999 matched=999 tables=333 stillQueued=0 claimConflicts=228
```

- 两个独立 `MatchUnit`（两个串行执行器，各自持有同一 `RedisMatchQueueStore` 与同一 `scope`），
  999 名玩家随机路由到两台 matcher，两者并发快照并调用 `claim`。
- 结果：999 人全部成桌（333 桌），无重复成桌、无丢人、队列清空；`claimConflicts=228` 表示
  228 次整桌领取因对手已抢先拿走部分成员而失败并按设计重试快照 —— 正是 A6-1 `zremIfAllPresent`
  原子领取要兜住的竞争窗口。
- 收尾用「队列头重复 join」触发裁决，最多 5 轮把残余队列排空后断言 `stillQueued=0`。

## 4. 结论与观察

1. 队列的 Lua 原子入队（按 `userId|` 前缀去重并刷新 TTL）与整桌原子领取在真 Redis 上行为正确，
   两台 matcher 并发不会重复成桌；冲突可重试收敛。
2. 单 matcher 模型下吞吐瓶颈是**串行 actor 的排队时间**（1000 人 / 333 桌量级下 handler p95 ≈ 0.22s，
   最慢 0.27s），匹配等待 p99 约 2.4s；该场景是「单组单 actor」的最坏情况，生产上可按组水平扩展。
3. 指标与结果口径一致（333 桌 = matched 333 = `matchJoined(matched)`；每人至多 1 次 `match.found`），
   可直接作为 A6-2 指标与 A6-1 队列正确性的回归基线。

## 5. 局限

- 本机单 JVM / 单 Redis 节点，未覆盖跨进程 gRPC 与网络抖动；
- 客户端线程数固定 48，未做梯度压测与吞吐上限搜索；
- 未做长时间浸泡与内存增长观察；
- 均为开发机实测（Windows 11、JDK 25、Docker Redis 5.0.5），绝对值仅用于回归对比，不作为容量规划依据。


## 6. 2026-12-28 复跑（P4/P6 完成后）

- 被测对象已升级为通用 `MatchUnit` 与契约房型 `RoomType`（`room`/`match` purpose 中性口径），`MatchUnit` 按已注册 `RoomType.maxSeats()` 裁决。
- 环境：Windows 11 + JDK 25.0.4.1 + WSL Redis 8.0.5（127.0.0.1:16379，单机）。
- 命令：
  ```bash
  mvn -B -pl crossserver -am test -Dtest=CrossMatchLoadTest \
    -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=16379
  ```
- 结果（2026-12-28，2 条用例全绿，耗时 1.716s）：

```text
[load-test] scenario=two-matchers players=999 matched=999 tables=333 stillQueued=0 claimConflicts=305
[load-test] scenario=single-matcher players=1000 matched=999 tables=333 queued=1 joinHandler p50=26486us p95=36913us p99=42055us max=42637us | matchWait p50=0ms p95=0ms p99=7ms max=14ms
```

- 结论：真 Redis + 真 `MatchUnit` 在通用 `RoomType` 口径下仍满足「每人至多一次 `match.found`、每桌 3 名不同玩家、双 matcher 原子领取不重复成桌、队列清空」；1000 人 / 333 桌压测作为 P4/P6 复跑基线保留。
