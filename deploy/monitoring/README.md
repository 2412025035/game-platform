# 主服监控部署（Prometheus + Alertmanager + Grafana）

这一目录是 `mainserver` 指标出口的**部署侧**配置：抓取、告警规则、告警路由与看板。
指标本身由代码产生，说明在 `mainserver/docs/own-engine-deployment/option-flags-ops.md` §4.8；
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
| `prometheus.yml` | 抓取配置 + 规则/告警接线；target 走 `targets/*.yml`（file_sd） |
| `targets/game-server.yml` | 主服 target 列表：加一台就加一行，30 秒内自动生效，不用重启 |
| `alert-rules.yml` | 主服告警规则（可用性、会话、请求链路、调度、RPC、配置刷新、桥接自身、JVM，以及按 `release_group` 的对比告警） |
| `alertmanager.yml` | 路由/抑制规则；当前唯一真实渠道是邮件 → `2412025035@qq.com`（SMTP 凭据走环境变量） |
| `alertmanager.webhook.yml.example` | 其它渠道（企业微信 / 钉钉 / Slack / 通用 webhook）的模板 |
| `grafana/provisioning/` | 数据源与看板自动加载 |
| `grafana/dashboards/game-server-overview.json` | 总览看板（概览、请求链路、调度、RPC、配置刷新） |
| `grafana/dashboards/game-server-release-groups.json` | 按 `release_group` 对比新旧进程组（存活、会话、拒绝比例、RPC 失败、配置刷新、堆、重启） |

## 2.1 服务端 release_group 维度（M3 §4.2）

服务端灰度以「进程组 × 区服单元」为边界，观测按 `release_group` 聚合：

1. **抓取侧标签优先**：在 `targets/game-server.yml` 给每个进程组的 target 打
   `release_group: default | canary-a | canary-b`（白名单 `[A-Za-z0-9_.-]{1,32}`），
   同机多开时每个进程组用独立 metrics 端口。file_sd 30 秒内自动生效，零代码改动。
2. **进程侧标签（可选）**：主服启动参数 `-Dcom.zyd.game.metrics.releaseGroup=canary-a`
   或 `msConfig.xml` 的 `MetricsReleaseGroup`，让 `/metrics` 自身带 `release_group`
   （供 GM 看板直连或本地排查）。默认不配 = 不输出该标签，旧 series 不变。
   两处都配时 Prometheus 以抓取侧标签为准（进程侧会改名为 `exported_release_group`），
   部署时保持两处一致。
3. **Grafana**：`game-server-release-groups.json` 已随 provisioning 自动加载；
   **告警**：`alert-rules.yml` 的 `game-server-release-group` 组按组检查全部不可达、
   背压拒绝比例、RPC 失败比例、配置刷新失败。
4. **GM 灰度看板**：`gm.canary.prometheus-url` 指向 Prometheus（如
   `http://127.0.0.1:9090`），`GET /api/gm/canary/dashboard` 的 `serverReleaseGroups`
   即按 `release_group` 汇总的存活实例、会话、入站帧、拒绝/RPC 失败、配置刷新失败与平均耗时；
   未配置或 Prometheus 不可用时该区块降级显示，不影响看板其他区块。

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

- **服务发现**：target 走 `file_sd`（`targets/*.yml`，加服不用重启 Prometheus）。换成 Consul 或
  Kubernetes 服务发现时，只改 `prometheus.yml`，指标与看板不用动。
- **通知渠道（2026-12-18 推迟）**：配置已就绪（邮件 → `2412025035@qq.com`），但真实 SMTP 凭据 / 其它渠道
  **暂不配置** —— 项目开源，每份真实地址或密钥都会增加上传负担，而收益只在部署环境里。
  需要时在部署环境提供 `ALERT_SMTP_SMARTHOST` / `ALERT_SMTP_FROM` / `ALERT_SMTP_USERNAME` /
  `ALERT_SMTP_PASSWORD`（compose 已透传）即可，不用改代码。未提供时配置仍然合法，告警只在
  Alertmanager UI 里可见。企业微信/钉钉/Slack 参考 `alertmanager.webhook.yml.example`。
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

## 6. 生产部署（容器）

监控栈用容器部署。**是否与主服同机由你决定**，配置上只影响 `targets/`：

| 场景 | `targets/*.yml` 里的地址 |
|---|---|
| 监控与主服同一台机器 | `host.docker.internal:9100`（Docker Desktop；Linux 靠 compose 的 `extra_hosts`） |
| 监控在另一台机器 | 主服的内网 IP，如 `10.0.0.11:9100`（每台主服一行） |
| Prometheus 不在容器里 | `127.0.0.1:9100` 或内网 IP |

前提只有三条：

1. 每台主服开了指标端口（`-Dcom.zyd.game.metrics.port=9100`）；跨机时还要绑内网地址
   （`-Dcom.zyd.game.metrics.bindAddress=内网IP`）。
2. 网络可达：监控机 → 主服的 9100；`/metrics` 没有鉴权，只让 Prometheus 来源访问。
3. 一台机器多开主服时，每个进程用不同端口。

起法：

```powershell
docker compose --profile monitoring up -d prometheus alertmanager grafana
```

长期运行时建议在监控机上放一份 `deploy/monitoring/` 的副本并把 `targets/` 作为可编辑目录，
告警邮件的 SMTP 凭据由部署环境注入环境变量（或 `.env`，不入库）。

