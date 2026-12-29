# 跨服节点强杀混沌测试报告（A6-4）

- 日期：2026-12-27（初测）；2026-12-28（P4/P6 完成后复跑）
- 用例：`crossserver/src/test/java/com/zyd/game/crossserver/CrossServerNodeChaosTest.java`
- 被测对象：跨服宿主（`CrossServerHost` / `CrossShardCoordinator` / 自动接管链路）、控制面 `LeaseWatchdog`、
  真实玩法模块 `room`（`RoomModule`）与 `match`（`MatchModule`）
- 关联规划：`archive/module-docs/crossserver/cross-server-matchmaking-audit-and-plans-2026-12.md` §11.2 A6-4

## 1. 环境与场景

真实依赖，缺一即整类跳过（`Assume`，不假绿）：

| 项 | 取值 |
|---|---|
| 数据库 | 本机 Docker MySQL 5.7（127.0.0.1:13306，库 `platform_warzone`），经 `-Dwarzone.db.properties=<绝对路径>` 指定 |
| Redis | 本机 Docker Redis 5.0.5（127.0.0.1:16379），经 `-Dtest.redis.host` / `-Dtest.redis.port` 指定 |
| 进程模型 | 控制面 1 个独立 JVM + 跨服宿主 2 个独立 JVM（主 `PRIMARY` 承载 2 组 / 备 `STANDBY` 待命） |
| 接管参数 | 租约 TTL 15s、宽限 10s、看门狗巡检 3s（自动接管窗口约 25–35s） |
| 玩法模块 | 子进程按真实 `ServiceLoader` 装配 `room` / `match`（`-Dcrossserver.protoDir=<repo>/proto`） |

### 场景 1：房间承载主节点被强杀（`killedRoomOwnerLosesInMemoryRoomsAndStandbyTakesOver`）

1. 主节点上通过 `room.create` 建房（房主 100），再用当前代次 `room.enter` 进 100/101/102 三人（座位 0/1/2）；
2. `destroyForcibly()` 强杀主 JVM（无优雅停机，确认无 `STOPPED` 输出、进程已不在）；
3. 崩溃窗口内直连死节点的 `room.enter` 明确失败（异常或非 ok，而不是假装成功）；
4. 控制面看门狗在「租约过期 + 宽限」后把组判给备机，代次推进；
5. 断言：
   - 老房间为纯内存态，不随租约迁移：备机上 `room.enter` 老房回 `ROOM_NOT_FOUND`（轮询至备机装载完成后）；
   - 用崩溃前旧代次进新房回 `NOT_OWNER`（让调用方刷新路由，而不是误判版本或重新入房）；
   - 备机用新代次建房并进 300/301/302 三人，座位 0/1/2 成功。

### 场景 2：匹配主节点被强杀（`killedMatchOwnerKeepsQueueInRedisAndStandbyCompletesTable`）

1. 主节点上 501/502 两名玩家（同组两个区服）`match.join`，分别排到 position 1 / 2；
   队列键按组隔离：`match:g<group>:doudizhu:<bucket>`，Redis 队列长度 2；
2. 强杀主节点，确认进程已死；此时直接读 Redis，队列仍为 2 人（匹配进度不随节点丢失）；
3. 等控制面把组判给备机且代次推进；
4. 第三人 503 打到备机 `match.join`：前两人仍在队列，第三人立即凑成一桌（`position=0`），
   匹配完成后队列清空（剩余 0）。

## 2. 运行方式

```bash
mvn -o -pl crossserver test -Dtest=CrossServerNodeChaosTest \
  -Dwarzone.db.properties=C:/Users/Zyd/Desktop/Warehouse/game-platform/crossserver/target/test-db.properties \
  -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=16379
```

## 3. 实测结果（2026-12-27 初测；2026-12-28 复跑，JDK 25 / Windows，单机）

```text
Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 76.50 s
[chaos-test] scenario=room-owner-killed group=0 zone=1 epoch 1->2 oldRoom=doudizhu-1 -> ROOM_NOT_FOUND on standby, newRoom=doudizhu-1 seats=OK
[chaos-test] scenario=match-owner-killed group=0 zones=[1, 2] queuedBefore=2 survivedRedis=true thirdJoinPosition=0 remaining=0
```

- 两场景均通过，单场景约 25–40s（主要耗在租约过期 + 宽限 + 看门狗巡检 + 备机装载）。

### 3.1 2026-12-28 复跑（通用 `RoomUnit` / `RoomModule` / `MatchModule`）

- 环境：本机 MySQL 5.7.44（Windows 服务，127.0.0.1:3306，库 `platform_warzone`，`-Dwarzone.db.properties=gm/gm-db.properties`）+ WSL Redis 8.0.5（127.0.0.1:16379）+ 真实控制面看门狗与两个跨服子进程。
- 命令：
  ```bash
  mvn -B -pl crossserver -am test -Dtest=CrossServerNodeChaosTest \
    -Dwarzone.db.properties=gm/gm-db.properties \
    -Dtest.redis.host=127.0.0.1 -Dtest.redis.port=16379
  ```
- 结果：`Tests run: 2, Failures: 0, Errors: 0, Skipped: 0, Time elapsed: 69.54 s`；日志两场景均成功：
  ```text
  [chaos-test] scenario=room-owner-killed group=0 zone=1 epoch 1->2 oldRoom=doudizhu-1 -> ROOM_NOT_FOUND on standby, newRoom=doudizhu-1 seats=OK
  [chaos-test] scenario=match-owner-killed group=0 zones=[1, 2] queuedBefore=2 survivedRedis=true thirdJoinPosition=0 remaining=0
  ```
- 结论：purpose 中性化为 `room`/`match` 后，通用 `RoomUnit` 与 `MatchModule`/`MatchUnit` 的强制接管语义不变。

## 4. 结论

1. **有状态房间的故障语义符合设计**：租约接管只恢复「组」的承载权，不恢复内存里的房间；
   老房在新主上明确回 `ROOM_NOT_FOUND`，旧代次请求回 `NOT_OWNER`，新代次可以正常建房开局。
2. **无状态匹配器的故障语义符合设计**：队列在 Redis，节点死亡后进度保留；
   新主接管后第三个请求即可把剩余两人凑成一桌并清空队列。
3. **房间请求在真实 actor 环境下的两个缺陷已在本次落地中修复**（见下）：
   - `RoomUnit` 在分片 actor 内再向同一 actor `dispatcher.call` 导致自锁（`DEADLINE_EXCEEDED`）
     → 用 `ThreadLocal<Boolean>` 标记「已在分片 actor 上」，此上下文内联执行；
   - 宿主启动未加载协议描述符 / 映射池导致房间协议运行时不可用
     → `CrossServerBootstrap` 按 `crossserver.protoDir`（部署包默认 `proto/`）在启动期加载
     `ProtobufDescriptorPool` / `ProtobufMappingPool`，仅当 purpose 含 `room` 且目录缺失时启动失败。
4. **附带发现并修复的交接竞态**：新主只能靠 `assignmentsOf` 轮询发现自己获得的新组，原固定 30s 间隔
   长于「租约 TTL 15s + 宽限 10s」的看门狗窗口，导致四进程切主用例中新组尚未装载就被切回原主。
   已把协调器「拿指派」间隔改为 `min(30s, 租约 TTL / 2)`（见 `CrossShardCoordinator`），
   并补单测 `newlyAssignedShardShouldBeDiscoveredBeforeWatchdogCanFailItBack`；
   `FourProcessEndToEndTest` 由失败转为 19.07s 通过。

## 5. 局限与未覆盖

- 只覆盖单机多进程强杀（无网络分区、无真实多机时钟偏移、无进程冻结 / 假死场景）；
- 只验证「租约接管 + 业务语义」，不覆盖玩家断线补偿 / 重开策略（属产品规则，规划已注明）；
- 未覆盖连续多次杀节点、两个节点交替故障、Redis 主从切换等复合故障；
- 控制面接管窗口按测试配置（TTL 15s + 宽限 10s + 巡检 3s）设置，生产数值不同窗口会按比例放大。
