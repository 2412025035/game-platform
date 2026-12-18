# 主服监控部署（Prometheus + Alertmanager + Grafana）

这一目录是 `mainserver` 指标出口的**部署侧**配置：抓取、告警规则、告警路由与看板。
指标本身由代码产生，说明在 `mainserver/docs/own-engine-deployment.md` §4.8；
指标名以 `mainserver/src/main/java/com/zyd/game/gameserver/monitor/` 下的
`LegacySeriesBridge.java` 与 `MicrometerEngineMetrics.java` 为准。

## 0. 前提：先打开主服的指标端口

指标出口**默认关闭**。不配置端口时主服根本不监听，Prometheus 抓到的一直是 `up=0`：

```powershell
# 启动参数或 msConfig.xml（MetricsPort）
-Dcom.zyd.game.metrics.port=9100
# 只有 Prometheus 不在本机时才需要绑到内网地址（配合防火墙限定来源）
-Dcom.zyd.game.metrics.bindAddress=0.0.0.0
```

启动日志里应看到：

```
<MetricsRuntime> Prometheus 指标出口已启动：http://127.0.0.1:9100/metrics（…）
```

自查（不装任何监控组件也能做）：

```powershell
Invoke-WebRequest -UseBasicParsing http://127.0.0.1:9100/metrics
```

**安全红线**：`/metrics` 没有鉴权，会暴露在线会话、调度作业、RPC 方法与配置刷新情况。
默认只绑回环地址；跨机抓取只绑内网地址，用安全组/防火墙只放行 Prometheus。
**绝不能直接暴露公网。** 同一台机器多开主服时，每个进程必须用不同端口。

## 1. 一键起（本机开发）

在仓库根：

```powershell
docker compose --profile monitoring up -d
```

| 服务 | 地址 | 说明 |
|---|---|---|
| Prometheus | <http://localhost:9090> | 抓取 `host.docker.internal:9100`，规则见 `alert-rules.yml` |
| Alertmanager | <http://localhost:9093> | 告警只在这里可见（未接通知渠道） |
| Grafana | <http://localhost:3000> | 默认 `admin/admin`（`GRAFANA_ADMIN_PASSWORD` 可改）；看板已自动加载 |

不启用监控时，`docker compose up -d` 的行为与以前一样（profile 里的服务不会被拉起）。

主服不在本机时，改 `prometheus.yml` 的 `targets`（每台主服一个目标）。

## 2. 文件

| 文件 | 作用 |
|---|---|
| `prometheus.yml` | 抓取配置 + 规则/告警接线；target 列表是静态的 |
| `alert-rules.yml` | 主服告警规则（可用性、会话、请求链路、调度、RPC、配置刷新、桥接自身、JVM） |
| `alertmanager.yml` | 分组/抑制规则；`receivers` 目前是占位 |
| `grafana/provisioning/` | 数据源与看板自动加载 |
| `grafana/dashboards/game-server-overview.json` | 总览看板（概览、请求链路、调度、RPC、配置刷新） |

## 3. 告警规则的口径（改规则前必读）

- **只有平均值，没有分位数**：自建 `Timer` 只导出 `_count` / `_sum`，没有直方图桶，所以
  `game_engine_request_duration_seconds` 只能算平均耗时。要 P99 必须先在代码里配
  `publishPercentileHistogram`，那不是改规则能解决的。
- **轮数与失败是不同来源**：`game_config_reload_rounds_total` / `game_config_reload_failures_total`
  直接读缓存（绝对累计）；`game_config_reload_reporter_failures` 是 reporter 推的增量。
  告警用前者配 `increase()`；后者只用于交叉核对，不要对它再求 `increase`。
- **`up == 0` 先分清「没启用」还是「挂了」**：没配 `metrics.port` 时主服本来就不监听。
  `GameServerDown` 的说明里写了这一条。
- **阈值是起点**：每条规则的注释写了「为什么」和「怎么查」，按实际量调。

## 4. 已知限制 / 后续

- **服务发现**：目前是静态 `targets`。换成 `file_sd`、Consul 或 Kubernetes 服务发现时，
  只改 `prometheus.yml`，指标与看板不用动。
- **通知渠道**：`alertmanager.yml` 的 `receivers` 是占位。接邮件/企业微信/钉钉/Slack 时，
  密钥走环境变量或外部文件，不要提交进仓库。
- **Grafana 持久化**：看板可以改，但 UI 里的修改不会写回 `deploy/monitoring/` 的 JSON；
  以文件为准（`allowUiUpdates` 打开只是为了调试）。
- 不同版本镜像的配置格式可能有差异（尤其是 Alertmanager 的 `matchers` 语法，
  这里用的是 0.28 的写法）。升级镜像时先跑 `docker compose --profile monitoring config` 与一次启动。

## 5. 启动验证记录（2026-12-18，本机 Windows + Docker Desktop）

实测：`docker compose --profile monitoring up -d prometheus alertmanager grafana` 后

| 检查 | 结果 |
|---|---|
| 容器 | `zyd-game-prometheus` / `zyd-game-alertmanager` / `zyd-game-grafana` 全部 Up |
| Prometheus 规则 | `/api/v1/rules` 返回 `game-server` 组 **16 条**规则，全部加载 |
| Prometheus target | `host.docker.internal:9100` → `health=down`（主服未开指标端口时的预期状态） |
| Alertmanager | `/api/v2/status` 集群 `ready`，配置已加载 |
| Grafana | `/api/health` = `ok`；看板「游戏主服总览 / Game Server Overview」已自动加载 |

**注意**：`docker compose --profile monitoring up -d` 会把默认 profile 的 MySQL / Redis 也一并创建。
本机已有常驻 MySQL 占用 3306 时，MySQL 容器会起不来（`ports are not available`）并让整条命令报错，
但监控服务本身不受影响 —— 此时只起需要的服务：`up -d prometheus alertmanager grafana`，
或用 `MYSQL_HOST_PORT` 换端口。

