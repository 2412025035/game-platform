# M2 施工设计：版本化路由快照与登录期版本门槛

> 日期：2026-12-24。
> 状态：**✅ 已完成并验收（2026-12-31）**。终态口径以 `docs/plans/todo/clean-final-state-refactor-2026-12-28.md` §2.1 为准：控制面 `control_plane_unit_route` 与 `game_unit_lease` 同事务签发唯一权威快照；删除静态目录回落与旧 3 参 `ZoneRoute`；启动期就绪断言；TTL/`HELD`/非 ACTIVE fail-closed；`/zones` 展示门槛、`/choose` 403 硬拦；启用 `minClientAsset` 与部署侧引导层 `no-cache`。
> 验收证据：`archive/reports/m2-dynamic-route-snapshot-2026-12-31.md`（L2 全量 5238/0/0/2，基线已校准；静态守卫 M2 项 0 命中）。
> 历史评审记录（2026-12-27，以下正文中的「保留旧 3 参构造」「退回静态目录」「空门槛放行」等已被上述终态口径取代，仅作历史）：已评审确认，按推荐口径实施。
> 评审记录（2026-12-27）：已评审确认，按推荐口径实施。确认项：静态目录叠加控制面版本化快照；快照超 TTL fail-closed 不回落静态 peer（建议 TTL ≥ 3×60s）；`ZoneRoute` 只追加字段保留旧构造；`/zones` 只追加字段、`/choose` 在 `canary.visible` 后加版本门槛 403；`minClientVersion` 可先启用，`minClientAsset` 随 A0–A6 已具备可启用；动态覆盖按解析后的 `zoneUnitId` 生效。
> 总纲：`docs/plans/todo/canary-release-master-plan-2026-12-24.md` §5、§8。
> 目标形态：`docs/plans/todo/process-group-canary-design-2026-12-24.md` §3、§7。
> 前置：M1（`archive/plans/done/m1-control-plane-drain-design-2026-12-24.md`）已落地；A0–A6 提供客户端资源版本标识。

## 1. M2 的目标与非目标

**目标**：让登录网关从「只读静态 `ZoneUnit.NodeId` / `nodeconfig`」升级为「读控制面发布版本化路由快照」，并在登录期用 `minClientAsset` / `minClientVersion` 拦住旧客户端进入新进程组区服。

**非目标**（留到 M3）：
- 不把 `cross_shard_lease` 纳入统一控制面（M3）；
- 不做按 `release_group` 的自动熔断与发布状态机（M3）；
- 不改 `/login/zones` 的既有字段语义（只追加，不删改）。

## 2. 现有登录链路事实（施工基线）

| 位置 | 现状 | M2 的改动 |
|---|---|---|
| `loginserver/.../zone/ZoneRoute.java:4-25` | `record ZoneRoute(int zoneId, int zoneUnitId, String peer)`；`peer=null` 默认、`""` 不可用 | 追加 `releaseGroup`、`ownerEpoch`、`minClientAsset`、`minClientVersion`、`routeVersion`；**保留旧 3 参构造与静态工厂**，存量调用不破 |
| `loginserver/.../zone/ResourceZoneLoader.java:80-135` | 读 `zoneconfig + zoneunit + nodeconfig + zonemergerecord`；`zoneunit.NodeId → nodeconfig.PeerHostPort` 生成 `ZoneRoute`；`LoadedZones(zones, routes)` | 保留静态目录加载；**新增动态路由覆盖层**（由控制面快照按 `zoneUnitId` 覆盖 `peer` 与门槛字段） |
| `loginserver/.../zone/ResourceZoneDirectory.java:29-110` | 60s 刷新，失败保留旧值；`allRoutesHavePeers()` 就绪检查 | 合并静态目录与动态快照；动态快照失效超 TTL → 该单元 `peerMissing()`（fail-closed），**不回落静态 peer** |
| `loginserver/.../zone/MergeRouteIndex.java:21-39` | 合服老区号 → 目标 `zoneUnitId` + `peerByUnit` | 覆盖层作用于**解析后的目标 `zoneUnitId`**，因此合服老区自动继承新 peer |
| `loginserver/api/LoginController.java:330-380` `/zones` | 计算 `canaryGroup`，按 `canary.visible` 过滤，回显 `ZoneDirectoryView.canaryGroup` | 追加 `layers`（M2 可先空）与 `routeVersion`；不可选区服仍展示但 `selectable=false` |
| `loginserver/api/LoginController.java:416-505` `/choose` | 取 `zoneDirectory.route(zoneId)` → `peerMissing` 拒绝 → `canary.visible` 重校验 → `accountService.resolveOrCreateUser(..., route.peer())` → 返回 `resolved.hostPort()` | 在 `canary.visible` 之后增加**版本门槛校验**；用动态 `route.peer()` 指向新进程组 |
| `loginserver/api/ZoneDirectoryView.java:19,66-90` | `ZoneView(zoneId, zoneUnitId, name, hostPort, state, selectable, mergedFrom, lastLogin)` + `canaryGroup` | 追加 `minClientVersion` / `minClientAsset` / `releaseGroup`（或整包放顶层 `routeVersion` + 每服门槛），用于客户端提示"需更新" |

> **关键事实**：`/choose` 最终返回给客户端的 `hostPort` 来自目标 owner 的 `resolveOrCreateUser` 回包（`LoginController.java:479,503`），不是来自 `zoneDirectory`。因此动态路由层只需保证 `route.peer()` 指向正确进程组，无需伪造客户端直连地址。

## 3. 控制面路由快照契约（M2 最小版）

控制面在 M1 的 `game_unit_lease` 基础上发布版本化快照；数据面拉取后按 `zoneUnitId` 覆盖静态路由。

```
ControlPlaneRouteSnapshot {
  long   routeVersion;          // 单调递增，0 = 静态模式
  long   loadedAtMs;            // 控制面签发时刻
  long   ttlMs;                 // 快照有效期；超期 fail-closed
  Map<Integer, UnitRoute> units; // key = zoneUnitId
}

UnitRoute {
  int    zoneUnitId;
  String releaseGroup;          // 例如 "r-2026-12-24"
  String peerHostPort;          // 新进程组的 PeerHostPort（必须与 nodeconfig/部署一致）
  long   ownerEpoch;            // 与 game_unit_lease.OwnerEpoch 一致
  String state;                 // ACTIVE / DRAINING / FENCED（非 ACTIVE → peer 不可用）
  String minClientAsset;        // 例如 "b-shell-2026-12-24-xxx"，空 = 不要求
  String minClientVersion;      // 例如 "1.2.0"，空 = 不要求
}
```

**发布来源与一致性**：
- `ownerEpoch` / `state` 以 `game_unit_lease` 为准；`releaseGroup` / `peerHostPort` / `minClientAsset` / `minClientVersion` 由控制面在 M1 的 `PlacementLeaseStore` 同步维护（可复用同一资源库表追加列，或独立 `control_plane_unit_route` 表；M2 推荐**独立表 + 与 `game_unit_lease` 同事务更新**，避免 M1 零 DDL 被破坏）。
- `routeVersion` 每次归属或门槛变化 +1；`OwnerEpoch` 只随所有权变化 +1（两者职责不同，不混用）。
- 动态模式判定：控制面快照存在且 `routeVersion > 0` → loginserver 启用覆盖层；无快照或显式停用 → 完全退回静态目录（与 M0/M1 行为一致，保证可回滚）。

## 4. 四项具体代码改动

### 4.1 `ZoneRoute` 扩展（向后兼容）

```java
public record ZoneRoute(int zoneId, int zoneUnitId, String peer,
                        String releaseGroup, long ownerEpoch,
                        String minClientAsset, String minClientVersion,
                        long routeVersion) {
    public static final String USE_DEFAULT_PEER = null;
    public static final String STATIC_GROUP = "static";

    // 保留旧签名，静态目录与存量测试零改动
    public ZoneRoute(int zoneId, int zoneUnitId, String peer) {
        this(zoneId, zoneUnitId, peer, STATIC_GROUP, 0L, "", "", 0L);
    }
    public static ZoneRoute defaultPeer(int zoneId, int zoneUnitId) { ... }
    public static ZoneRoute unavailable(int zoneId, int zoneUnitId) { ... }

    public boolean requiresClientGate() {
        return (minClientAsset != null && !minClientAsset.isBlank())
            || (minClientVersion != null && !minClientVersion.isBlank());
    }
}
```
- 校验：`peerMissing()` 等既有方法不变；新增字段为空/0 表示「静态模式、无门槛」。
- `MergeRouteIndex.build` 仍可使用 3 参构造；覆盖层在 `LoadedZones` 构造**之后**按目标 `zoneUnitId` 统一替换，合服老区自动继承。

### 4.2 `ControlPlaneRouteStore` + `ResourceZoneDirectory` 覆盖层

- 新增 `loginserver/.../zone/ControlPlaneRouteStore`（接口 + JDBC 实现）：
  - `Optional<ControlPlaneRouteSnapshot> load()`：读控制面路由快照表；表不存在或无行 → 空（静态模式）。
  - 加载失败**不返回空快照**（沿用 `ResourceZoneDirectory.java:19-22` 的口径：库抖动不能等于「所有服无主」），保留上一份并在超 TTL 时对该单元 fail-closed。
- `ResourceZoneDirectory.current()` 每次刷新同时拉静态目录与动态快照；`LoadedZones` 增加 `routeVersion` 与「动态快照过期单元集合」：
  - 对快照中 `state != ACTIVE` 或 `ownerEpoch` 冲突的单元 → `ZoneRoute.unavailable(zoneId, zoneUnitId)`（保持 `peerMissing()` 语义）；
  - 对 TTL 超期但静态目录仍存在的单元 → **不回落静态 peer**，标记不可用（`ResourceZoneDirectory.allRoutesHavePeers()` 随之变 false，就绪检查可见）；
  - 其余单元用 `UnitRoute.peerHostPort` + 门槛字段替换静态 `ZoneRoute`。

### 4.3 登录期版本门槛（`/zones` 展示 + `/choose` 硬拦）

**`/zones`**（`LoginController.java:330-380`）：
- 在 `ZoneDirectoryView.ZoneView` 追加 `releaseGroup` / `minClientVersion` / `minClientAsset`；对不满足门槛的区服保留展示，但 `selectable=false`、`state="UPDATE_REQUIRED"`，前端据此提示更新而非"不能进"。
- 顶层追加 `routeVersion` 供排障与观测（"这次选服依据哪一版路由"）。

**`/choose`**（`LoginController.java:440-480`）：
- 在 `peerMissing()` 与 `canary.visible` 校验之后、`resolveOrCreateUser` 之前增加：
```
if (route.requiresClientGate() && !clientSatisfies(request.clientVersion(), request.clientAssetBuild(), route)) {
    auditLog.chooseRejected(client, accountId, request.zoneId(), "CLIENT_VERSION_TOO_OLD");
    throw new ResponseStatusException(HttpStatus.FORBIDDEN, "CLIENT_VERSION_TOO_OLD");
}
```
- 版本比较口径：`minClientVersion` 用语义化版本比较（非字典序）；`minClientAsset` 与客户端 `h5.shell.buildId` 比对（A0–A6 打通后由 `/login/zones` 或登录请求带入 `clientAssetBuild`）。**空门槛 = 不拦**，保证 M2 灰度期间只对新组生效。
- 拒绝必须写审计日志，与 `ZONE_CANARY_HIDDEN`、`ZONE_PEER_UNAVAILABLE` 同级，供 S1 按组观测。

### 4.4 客户端接回收显（与 A0–A6 联动）

- `/login/zones` 已回显 `canaryGroup`（`ZoneDirectoryView.java:19`）；A0–A6 打通 `rememberCanaryGroup` 后，客户端把该值写入本地偏好供 `client/src/hotupdate/groups.ts` 使用。
- M2 追加的 `routeVersion` / `minClientAsset` 不要求客户端改动即可上线；客户端后续用 `minClientAsset` 触发 W1 资源更新提示。

## 5. 发布一档的标准时序（M2）

```
控制面: 按 M1 完成 unit U 的排空与切主（ownerEpoch=E→E+1）
        → 同事务写 control_plane_unit_route：releaseGroup=r1, peerHostPort=新组,
          minClientAsset=..., minClientVersion=..., routeVersion=V+1
loginserver: 下次刷新（≤60s，可配置缩短）拉到 V+1
        → LoadedZones 中 unit U 的路由覆盖为新组 peer
客户端: /zones 看到新门槛；旧客户端点选 → selectable=false / UPDATE_REQUIRED
        /choose 直连绕过 → 403 CLIENT_VERSION_TOO_OLD
新客户端: /choose → route.peer() 指向新组 → resolveOrCreateUser 落新组
        → 返回新组 hostPort，玩家进入 r1 区服
```
**回滚**：控制面把 `control_plane_unit_route` 指回旧组 peer 并 `routeVersion+1`（M1 的 owner 回退同步完成）；loginserver 下一轮刷新自动生效。紧急情况下停用动态覆盖层 → 完全退回静态目录（M0 行为）。

## 6. 测试清单（确定性）

| 用例 | 验证 |
|---|---|
| `ZoneRouteTest`（新/扩展） | 旧 3 参构造与静态工厂兼容；`requiresClientGate`；缺字段 = 静态模式 |
| `ControlPlaneRouteStoreTest`（新） | 表不存在/无行 → 静态模式；`routeVersion` 单调；加载失败保留旧值 |
| `ResourceZoneDirectoryTest` 增补 | 动态覆盖按 `zoneUnitId` 生效；`state!=ACTIVE` 与 TTL 超期 fail-closed，**不回落静态 peer** |
| `MergeRouteIndex` + 覆盖层 | 合服老区号解析后继承新 peer |
| `LoginControllerTest` 增补 `/zones` | 追加字段不破坏既有 JSON；旧客户端区服 `selectable=false` |
| `LoginControllerTest` 增补 `/choose` | 旧客户端 403 `CLIENT_VERSION_TOO_OLD` 并写审计；空门槛放行；直连绕过被拒 |

## 7. 风险与边界

1. **TTL 与缓存间隔**：`ResourceZoneDirectory` 默认 60s 刷新；控制面快照 TTL 必须显著大于刷新间隔（建议 ≥ 3×），否则正常抖动会触发大面积 fail-closed。
2. **`PeerHostPort` 一致性**：动态快照中的 `peerHostPort` 必须与新组部署的 `LocalEndpoint` / `nodeconfig` 逐字一致（`mainserver/docs/own-engine-deployment.md:92-102`），否则 `/choose` 的 `resolveOrCreateUser` RPC 连不上。
3. **版本门槛与 W1 顺序**：M2 的 `minClientAsset` 依赖 A0–A6 让客户端能按 build 桶真正加载；在 A0–A6 未落地前，只启用 `minClientVersion`（或不启用门槛），避免出现"提示更新但更新不生效"。
4. **观测前置**：S1 按组统计未就绪时，M2 的放量步长仍限制在 1 内部服 → 1 小服。
5. **不碰 `canary.visible`**：区服可见性仍由 `CanaryRouter.visible` + `canary:<组>` 控制，与动态路由覆盖层正交；两者叠加即可实现"指定账号组先看到并进入新进程组区服"。

## 8. 验收标准

- 新旧进程组并存时，同一 `zoneUnit` 的 `/zones` 与 `/choose` 都指向同一进程组，合服老区号同样一致；
- 控制面快照失效超 TTL → 目标单元 `peerMissing()`，不能静默回落旧 peer；
- 低于 `minClientVersion`/`minClientAsset` 的客户端在 `/zones` 显示需更新、在 `/choose` 被 403 硬拦并写审计；空门槛不影响存量部署；
- 停用动态覆盖层后全链路 100% 退回 M0/M1 静态行为，无需重启游戏服；
- loginserver、`mainserver` 相关单测与回归全绿。
