# Redis 部署指南：单实例与 Cluster

日期：2026-12-26
适用范围：`game-platform` 中 `mainserver` 与 `loginserver` 的会话/缓存 Redis 部署。
关联：`archive/plans/done/login-gateway-package-and-env-plan-2026-12-26.md`、
`docs/reference/user-guide.md`、`loginserver/src/main/dist/conf/application.yml.example`。

## 1. 先看结论

| 部署形态                          | 本项目现状                                                               | 适用场景                                                     |
|-----------------------------------|--------------------------------------------------------------------------|--------------------------------------------------------------|
| 单实例 + 连接池（可含多个逻辑库） | **已支持**：`RedisManager` 使用单地址 `JedisPool`；连接规格带 `database` | 当前开发/测试/生产单实例部署；单网关多环境时用不同逻辑库隔离 |
| Redis Cluster                     | **当前代码未支持**：单地址连接池、`SELECT` 逻辑库、跨键 Lua 均需改造     | 未来需要水平扩容/高可用分片时，需先完成客户端与键设计改造    |

**当前部署请使用单实例方案。** 不要把现有配置直接指向 Cluster 节点：会出现连接失败、`SELECT` 不支持或跨槽错误。

---

## 2. 单实例 + 连接池部署步骤

### 2.1 准备 Redis 实例

1. 确定一个可访问的 `host:port`（单实例只允许一个地址，多地址会在启动期报错）。
2. 按需配置 `redis.conf`：
    - `bind` 仅监听内网地址，禁止公网暴露；
    - `port` 使用约定端口；
    - `databases 16`（至少大于所有环境使用的最大逻辑库编号；默认 16，即 0–15）；
    - 设置持久化策略（RDB/AOF）与内存上限/淘汰策略；
    - 当前应用连接代码未提供密码/TLS 配置项，必须通过内网隔离、安全组、防火墙保护；如需密码或 TLS，需要先扩展连接层配置。
3. 启动 Redis 并验证：`redis-cli -h <host> -p <port> PING` 返回 `PONG`。

### 2.2 规划环境与逻辑库编号

- 每个逻辑环境分配一个**唯一**的 Redis 逻辑库编号；不同环境禁止共用同一个库。
- 同一环境的 `mainserver` 与 `loginserver` 必须使用**相同的 host、port、database**。
- 若多个环境共用同一 Redis 实例，逻辑库数量不能超过实例 `databases` 配置。

示例（`databases 16`）：

| 环境 | `envId` | Redis 实例       | 逻辑库 `database` | 说明                  |
|------|---------|------------------|-------------------|-----------------------|
| 开发 | 1       | `10.0.0.10:6379` | `1`               | 与资源库/网关保持一致 |
| 测试 | 2       | `10.0.0.10:6379` | `2`               | 不与开发/生产同库     |
| 生产 | 3       | `10.0.0.10:6379` | `3`               | 建议生产使用独立实例  |

> 特殊说明：逻辑库共用同一 Redis 进程内存与淘汰策略；对隔离要求高时，优先每个环境独立 Redis 实例。

### 2.3 配置各环境的资源库（`mainserver` 读取）

对每个环境的资源库执行/核对（库名以部署为准）：

1. `redissource`：
    - `AliasName`：`session`（或带前缀的节点别名，用途 `session` 必须一致）；
    - `Urls`：`host:port/db` 或 `host:port`（不带 `/db` 表示 0）；
    - `IsUsing = 1`。
2. `redisresourceconf`：
    - `redisSource` 的 `Source` 包含 `session`；
    - `connPool` 提供 `MaxTotal`、`MaxIdle`、`MaxWaitMillis`、`ConnectionTimeout`、`SoTimeout`、`IsTestOnBorrow`、
      `IsStartReadFromSlave=false`（缺参数启动期失败）。
3. `zoneunit.RedisNodeNames`：包含 `session`（或对应别名），否则区服取不到会话节点。
4. 进程启动时 `RedisConfigLoader` 会解析 `host:port/db`；`RedisNodeSpec` 把 DB 编号传给 Jedis 连接池（`database(db)`）。

示例：

```sql
INSERT INTO redissource (AliasName, Urls, IsUsing)
VALUES ('session', '10.0.0.10:6379/1', 1);

-- 按需更新 zoneunit 的 RedisNodeNames，包含 session
```

### 2.4 配置登录网关（`loginserver`）

在每个环境的网关配置中设置同一连接与逻辑库：

```yaml
login:
  redis:
    name: session                 # 必须是 session
    host: ${LOGIN_REDIS_HOST}
    port: ${LOGIN_REDIS_PORT}
    database: ${LOGIN_REDIS_DB}   # 与该环境资源库 Urls 的 /db 一致
    maxTotal: 16
    maxIdle: 8
    maxWaitMillis: 2000
    connectionTimeoutMs: 2000
    soTimeoutMs: 2000
```

部署方式：

- 容器/虚拟机通过环境变量注入 host/port/database；不要提交真实口令或地址到仓库；
- 启动顺序：Redis → 资源库配置完成 → `mainserver` → `loginserver`；
- 启动日志确认 Redis 节点就绪，且 `/actuator/health` 为 `UP`（就绪检查会检查 Redis 与目录，不泄露地址/口令）。

### 2.5 单实例多环境部署（同一 Redis）

1. 为每个环境建立独立资源库配置，`redissource.Urls` 指向自己的 `host:port/db`；
2. 每个环境启动独立 `mainserver` 时读取各自资源库；
3. 一个 `loginserver` 若服务多环境，在 `login.environments[]` 中按环境整块覆盖 `redis`（`host/port/database` 等），
   网关启动时会拒绝两个环境指向相同 `host:port/database`；`mainserver` 按对应环境资源库的 Redis 配置选择同一逻辑库。
4. 禁止两个环境配置相同 `host:port` + `database`。

### 2.6 验证与运维

- 登录后检查对应逻辑库键：`st_{token}`、`si_{userId}`、`sloc_{userId}`、`sploc_{userId}` 只出现在目标 DB：
  ```bash
  redis-cli -h <host> -p <port> -n <db> KEYS 'st_*'
  redis-cli -h <host> -p <port> -n <db> GET 'si_<userId>'
  ```
- 用另一环境 DB 查询，确认查不到同 token / 用户键（不能串库）。
- 检查连接数/内存/超时指标；逻辑库共享 `maxmemory`，需预留各环境总和。
- 变更数据库编号会导致旧会话无法读取：先停网关或完成登录切换窗口，再同时更新网关与资源库配置。
- Redis 故障恢复后需验证会话轮换/撤销、重连及限流相关行为；普通断线重连依赖原 token 在 TTL 内仍有效。

---

## 3. Redis Cluster 部署步骤（当前代码未支持，需改造后使用）

> 本节是未来迁移方案，**不是当前可执行上线步骤**。现有代码使用单地址 `JedisPool`，Cluster 客户端、连接配置、键设计和 Lua
> 多键操作都需要改造。

### 3.1 前置改造项（缺一不可）

1. **客户端**：把单地址 `JedisPool` 改为 Cluster 客户端（如 `JedisCluster`）或具备集群路由的封装；`redissource.Urls`
   支持多个种子地址（当前多地址会在启动期失败）。
2. **环境隔离**：Cluster 只支持 DB 0，不能使用 `database` 逻辑库；改为在键名前加环境命名空间（例如 `e{envId}:st_...`）或每环境独立
   Cluster。
3. **键槽设计**：Cluster 按 key 哈希到 16384 槽。当前会话 Lua 同时操作 `st_{token}` 与 `si_{userId}`，两者通常不在同一槽；必须：
    - 让相关键共享 hash tag（如 `{userId}`），或
    - 重构为单键结构/单槽脚本。
      `sloc_`/`sploc_` 用 `mset` 同时写两个键也需要同槽。
4. **跨键命令检查**：审计全部 `RedisNode` 调用，确认无跨槽 `mset`/Lua/事务；不满足的改为单键或 hash tag。
5. **部署配置**：准备至少 3 主 3 从（生产）；配置持久化、密码/TLS（若应用启用）、客户端超时与重试、监控。
6. **测试**：先完成单测/环回测试及隔离环境 Cluster 验证，再考虑生产。

### 3.2 Cluster 搭建步骤（改造完成后）

1. 准备 N 个 Redis 节点（推荐 3 主 + 3 从），每节点独立端口与持久化目录，配置 `cluster-enabled yes`、`cluster-config-file` 等。
2. 创建集群：
   ```bash
   redis-cli --cluster create \
     <host1>:<port1> <host2>:<port2> <host3>:<port3> \
     <host4>:<port4> <host5>:<port5> <host6>:<port6> \
     --cluster-replicas 1
   ```
3. 核对集群状态：`redis-cli --cluster check <host>:<port>`，确认槽完整、主从关系正确、集群状态 `ok`。
4. 配置应用：填写种子地址列表，按改造后的 Cluster 连接方式启动；确认无法使用 `SELECT` 选择逻辑库。
5. 数据迁移（若从单实例迁移）：停写或双写窗口 → 按槽迁移键（保留 hash tag 规则）→ 校验键数量与抽样值 → 切换客户端 → 观察。
6. 验证：登录→选服→会话轮换→撤销/踢人→重连；杀主节点验证从节点提升与客户端重连；确认所有环境键按命名空间隔离。

### 3.3 Cluster 注意事项

- 不支持 `SELECT` 逻辑库；不要沿用当前 `database` 隔离方案。
- 多键操作/脚本/事务必须在同一槽；否则报 `CROSSSLOT`。
- 故障转移期间可能出现短暂超时/重定向，客户端必须支持 `MOVED`/`ASK` 重试。
- 运维成本、监控和备份复杂度显著高于单实例；当前项目无强制扩容需求时，优先单实例或按环境独立实例。

---

## 4. 配置核对清单

- [ ] 当前部署形态已确认（单实例/Cluster），且与代码能力匹配
- [ ] 每个环境的 `host:port/database` 已登记，环境间无重复
- [ ] `redissource.Urls` 与网关 `login.redis` 的 host/port/database 一致
- [ ] `RedisNodeNames` 含 `session`（或对应别名）
- [ ] Redis 仅内网可达，未暴露公网；当前无认证/TLS 时已用网络隔离补偿
- [ ] 启动后就绪检查通过；登录后会话键落在正确 DB
- [ ] 普通断线重连、轮换/撤销、跨环境不串库已验证
- [ ] 若使用 Cluster：已完成客户端/键槽/无 DB 隔离改造，并能处理 MOVED/ASK 与故障转移
