# 外部业务库表清单（`user` / `account` / `channel` / `zone` / `config` / `warzone`）

> **来源（2026-12-29 重组）**：原 `docs/reference/database-schema.md` §4.1–§4.5；正文原样迁移，小节号沿用原文。
> 入口、库组、初始化与改表流程见 `docs/reference/database-schema.md`。本文件是 `game-platform` 读写的外部工程库表（本地镜像 `db/schema/90-external/`；权威结构由外部迁移链维护），资源库 `resource` 的现行清单见 `docs/reference/database/resource.md`。

### 4.1 `user`（库组 `USER` / `USER_LOG`）

| 表                      | 用途                                                                                                                                                                 | 谁在用                                               | DDL 出处                                                                                                |
|-------------------------|----------------------------------------------------------------------------------------------------------------------------------------------------------------------|------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| `userdata`              | 用户主表（`LatestLoginTime`/`LatestLogoutTime`/`LatestDeviceInfo`/`AddictionSeconds`/`IsAssistAccount`/`IdCard`/`SdkUserId`）；按 `userId` 路由到 `user_z<原始区号>` | `UserDAO`                                            | `20200220_184517` + `20201029_143500` + `20210424_195322` + `20211019_150724` + `20260511_183107`       |
| `majesty`               | 角色主体资料；`user.listRoles` 只批量读 `UserId/Nickname` 做角色名展示与包含筛选。与 `userdata` 同属 `user_z<原始区号>`，不是账号渠道昵称 `ThirdUserName`            | `UserDAO.selectRoleNames` / `PeerUserRolesOperation` | 外部 `20200806_160855`；本地最小列集见 `schema/90-external/user.schema.sql`，生产完整表由外部迁移链维护 |
| `useronlinerecord`      | 每天每用户在线秒数（注销时累加）                                                                                                                                     | `UserOnlineRecordDAO`                                | `20200220_184517` + `20220424_175901`（`armyId`）                                                       |
| `userloginrecord`       | 登录记录位图（按 `LoginIndex` 分片，位或累加）                                                                                                                       | `UserLoginRecordDAO`                                 | `20200220_184517`                                                                                       |
| `userplaystate`         | 玩家的游玩状态（防沉迷时长 / 限时活动）；登录校验会读                                                                                                                | `OwnerPlayStates` / `UserData`                       | `20200220_184517`                                                                                       |
| `c_usercounter`         | 用户级计数器（主键列 `UserId`）                                                                                                                                      | `CounterProvider`                                    | `20200219_184053`                                                                                       |
| `os_userobjectstorage`  | 用户级对象存储                                                                                                                                                       | `objectstorage`                                      | `20200219_184053`                                                                                       |
| `UserMonitorLogs<日期>` | 用户行为日志，**运行期自动建表**                                                                                                                                     | `UserLogWriter`（`USER_LOG` 组）                     | 代码内 `CREATE TABLE IF NOT EXISTS`                                                                     |

> **`business_open_record` 已从本地结构移除**（2026-12-04）：唯一引用它的
> `UserDAO.selectLatestLoginUserIdsWithBusinessOpen` 零调用方，本地登录链路用不到；
> 生产那张表仍由外部迁移链维护（见 §6 的建表缺陷记录）。

### 4.2 `account`（库组 `ACCOUNT`）

| 表                    | 用途                                                                                            | 谁在用                   | DDL 出处                                                  |
|-----------------------|-------------------------------------------------------------------------------------------------|--------------------------|-----------------------------------------------------------|
| `account`             | 账号主表（`FacilityId` 用于设备绑定；含 `Wechat*` 四列）                                        | `AccountDAO`             | `20200218_183816` + `20201201_212244` + `20250527_173212` |
| `accountdata`         | 注册/最近登录登出时间                                                                           | `AccountDAO`             | `20200218_183816`                                         |
| `account2zone`        | 账号在哪些区服有哪些 `UserId`                                                                   | `AccountDAO`             | `20200218_183816`                                         |
| `accountidcard`       | 实名信息（现有 `AccountDAO` 只对 `Name` 使用 `AES_ENCRYPT`；`IdCard` 明文存储，读取后直接校验） | `AccountDAO`             | `20201029_152800`                                         |
| `accountonlinerecord` | 账号级每日在线秒数/登录次数                                                                     | `AccountOnlineRecordDAO` | `20200218_183816`                                         |
| `c_accountcounter`    | 账号级计数器                                                                                    | `CounterProvider`        | `20200219_184053`                                         |

### 4.3 `channel`（库组 `CHANNEL`）

| 表                                      | 用途                                                                                 | 谁在用       | DDL 出处                              |
|-----------------------------------------|--------------------------------------------------------------------------------------|--------------|---------------------------------------|
| `channel2account0` / `channel2account1` | 渠道账号 → `AccountId`（`ChannelDAO` 的 SQL 是 `Channel2Account%s`，**按渠道分表**） | `ChannelDAO` | `20201028_201534` / `20201201_212244` |

> **新增渠道要同时建表**：`Channel2Account<channelId>`。漏建的症状是登录报「表不存在」，
> 而错误信息只带表名，不带「你少建了一张分表」。

### 4.4 `zone` / `config` / `warzone`

| 表                                       | 用途                                                       | 谁在用                                         | DDL 出处                            |
|------------------------------------------|------------------------------------------------------------|------------------------------------------------|-------------------------------------|
| `c_zonecounter` / `os_zoneobjectstorage` | 区服级计数 / 对象存储                                      | `CounterProvider`、`objectstorage`             | `20200219_184053`                   |
| `ZonePlatformOnlineLog<日期>`            | 区服在线日志，**运行期自动建表**（`utf8`，不是 `utf8mb4`） | `ZonePlatformOnlineLogWriter`（`ZONE_LOG` 组） | 代码内 `CREATE TABLE IF NOT EXISTS` |
| `c_counter` / `os_objectstorage`         | 通用计数 / 对象存储                                        | `CounterProvider`、`objectstorage`             | `20200219_184053`                   |
| `c_warzonecounter`                       | 战区级计数（外部工程的战区玩法，与 `misc.warzone` 无关）   | `CounterProvider`                              | `20201218_135500`                   |

### 4.5 `resource`（库组 `RESOURCE`，只读）

**权威结构是 `game-platform/db/schema/05-resource.schema.sql`（2026-12-02 起）**：16 张表一份最终 `CREATE`，
另有 `06-resource.schema.sql` 的 `game_unit_lease`（§4.6i）与 `07-resource.schema.sql` 的
`zone_register_counter` / `zone_register_reservation`（注册人数上限，§4.6k），
由 `LocalResourceDbInitializer` 从空库建出来（§5.0）。`mainserver` 只通过 `ResourceDbConfigLoader`
（连接来自 `ResourceRoot.jdbc()`）读配置， **不建表、不写**（心跳表 `ZoneState` / `ZonePlatformState` 除外，它们是 `REPLACE`
写入）。
外部迁移链（`server/db/**`）只作为历史参考，不再参与建库。
