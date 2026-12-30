# proto —— game-platform 自有协议定义的单一出处

本目录放**作者自有**的 `.proto` 与它们的构建产物（`.ds`、cmd 映射 `.xml`）。
目的是让协议定义与消费它的模块分开：一份协议可能被多个模块消费，放在某个模块里，
第二个消费方出现时就必然多出一份拷贝，而两份拷贝迟早会漂移（改了一份、`.ds` 用的是另一份）。

**本目录就是全工程 proto 的唯一来源**：引擎、发行包、`windowbench` 与运维探针一律只认当前仓库的
`proto/`，不再读取外部工程目录（例如 `pjc5`）的生成产物。

## 目录规则：镜像消费方 Java 包（2026-12-03 定）

**目录层级跟消费它的 Java 代码的包层级一致**。这样「这份 `.ds` 是给谁的」由路径本身回答，
不需要靠 README 记。取代此前的「一个协议面一个短目录名」规则。

```
proto/
├── README.md
└── com/zyd/game/
    ├── gameserver/
    │   ├── user/                            # 消费方 com.zyd.game.gameserver.user（UserCommandListeners）
    │   │   ├── user_messages.proto          # package com.zyd.game.gameserver.user
    │   │   ├── ds/user_messages.ds
    │   │   └── mapping/user.xml
    │   ├── user/mail/                       # 消费方 com.zyd.game.gameserver.user.mail（MailListeners）
    │   │   ├── mail.proto                   # package com.zyd.game.gameserver.user.mail
    │   │   ├── ds/mail.ds
    │   │   └── mapping/mail.xml
    │   └── module/activity/                 # 消费方 com.zyd.game.gameserver.module.activity（ConfigHandshakeListeners）
    │       ├── config_handshake.proto       # package com.zyd.game.gameserver.module.activity
    │       ├── ds/config_handshake.ds
    │       └── mapping/config_handshake.xml
    └── rpc/
        ├── peer/peer.proto                  # 消费方 com.zyd.game.rpc.peer（server-rpc）；.ds 在 server-rpc 里
        └── warzone/warzone.proto            # 消费方 com.zyd.game.rpc.warzone（server-rpc）；.ds 在 server-rpc 里
```

**`package` 是否也镜像 Java 包，取决于它在不在线上字节里**：

- **CmdPb 协议（`gameserver/**`）**：protobuf 线格式只带字段号与类型，不带包名/消息名，
  所以 `package` 也改成 Java 包名（`com.zyd.game.gameserver.*`）是安全的；
- **gRPC 协议（`rpc/**`）**：`package` 会拼成 gRPC 的服务全名（方法路径
  `/<package>.<Service>/<Method>`），**在线上字节里**。`zyd.rpc.peer.v1` / `zyd.rpc.warzone.v1`
  必须保持冻结 —— 滚动重启期间新旧进程并存，改服务名会让双方互相 `UNIMPLEMENTED`。
  所以这两个只归位目录，`package` 保持 `zyd.rpc.*.v1`，Java 包由 `option java_package` 给出
  （已经是 `com.zyd.game.rpc.*`）。

两条摆放判据：

- **产物跟着「唯一消费模块」走**：`rpc/peer` / `rpc/warzone` 只被 `server-rpc` 消费，所以 `.ds` 放
  `server-rpc/src/main/resources/rpc/<面>/`，跟着那个 jar 发布（本目录只留 `.proto` 定义）；
- **产物留在协议目录，当且仅当它被多个消费方共用**：`user` / `user/mail` / `module/activity`
  的 `.ds` 同时给服务端与探针/客户端用，所以留在各自协议目录里。

## 编写规则：cmd 写在注释里（2026-12-07 定）

`.ds` 与 `mapping/*.xml` 都不再手写，它们是 `game-platform/tools/proto-gen` 从下面这些注释推导出的产物。

### 消息级标签（顶层 `message` 的上一行，中间不能有空行）

| 标签                          | 含义                         | 生成的 XML                            |
|-------------------------------|------------------------------|---------------------------------------|
| `// @req <cmd> <说明>`        | 上行请求，要求同 cmd 有回包  | `<req cmd=... message=... desc=.../>` |
| `// @req-oneway <cmd> <说明>` | 上行请求，明确没有回包       | 同上                                  |
| `// @resp <cmd> <说明>`       | 请求对应的下行回包           | `<resp .../>`                         |
| `// @push <cmd> <说明>`       | 服务端主动推送 / 通知        | `<resp ... kind="push"/>`             |
| 不写标签                      | 纯数据结构（如 `MailEntry`） | 只进 `.ds`，不进映射                  |

规则：

- 一个顶层 `message` 只能有一个标签；上下行是**两个 message**，不要写在一起。
- 标签必须紧贴 `message` 上一行。中间夹空行时 protoc 会把它归入 detached comments，
  工具会直接报错（这正是「写了标签却没生成」最常见的原因）。
- 字段 / 嵌套 message / enum / service 上出现标签一律报错。
- 普通说明里出现 `req=0_0` 这类文本不会被误认：工具只认行首的 `@req` / `@resp` / `@push` / `@req-oneway`。
- 说明里不能出现连续两个减号，它会破坏生成的 XML 注释。

### 文件级指令（第一条声明之前）

| 指令                                       | 作用                | 默认值                                    |
|--------------------------------------------|---------------------|-------------------------------------------|
| `// @mapping <文件名.xml>`                 | 覆盖映射文件名      | `<协议文件名>.xml`，位于同目录 `mapping/` |
| `// @ds-out <相对 game-platform 根的路径>` | 覆盖 `.ds` 输出路径 | 同目录 `ds/<协议文件名>.ds`               |

`rpc/peer` 与 `rpc/warzone` 用 `@ds-out` 把产物放进 `server-rpc/src/main/resources/rpc/...`；
它们没有 cmd 标签（gRPC 协议面），所以只产出 `.ds`。

### 为什么 `push` 与 `resp` 在运行期是同一张表

推送与回包在线上是**同一种帧**（下行帧里没有推送标志位，序号恒 0），发送出口也是同一个
（`PbResponseSender`，见其类注释）。所以 `@push` 生成的仍是 `<resp>`，只多一个 `kind="push"` 属性：
映射池把它们放进同一张 `RESPONSE` 表（引擎的 `CmdPbMessageMapping`、压测端的 `PbCodec.decodeResponse`
都只查这一张），`ProtobufMappingPool#isPush(String)` 提供「这条下行是不是服务端主动发起」的元信息。
拆分第三张表会让上述两处查询点与已有映射文件全部失配，所以不做。

## 运行期怎么加载

引擎的 `CmdPbMessageHandler` 只认两个系统属性，两个都是 `;` 分隔的多路径：

- `com.zyd.game.engine.protoDescSetPath`：目录递归扫 `.ds`；
- `com.zyd.game.engine.protoMappingPath`：目录递归扫 `.xml`。

因为两个池都递归、按扩展名过滤，**两个键都指向 `game-platform/proto` 根即可**一次读到全部协议面：

```
-Dcom.zyd.game.engine.protoDescSetPath=game-platform/proto
-Dcom.zyd.game.engine.protoMappingPath=game-platform/proto
```

`mainserver` 的 `msConfig.xml` 里 `ProtoDescSetPath` / `ProtoMappingPath` 就是这么配的
（相对路径按仓库根解析），IDE 里零参数即可起。运维探针的默认 `--proto-root` 也是当前仓库的 `proto/`（可用 `--proto-root` 或 `ops.properties`
的 `protoRoot` 覆盖）。

两个路径必须**一次性**交给同一次 `loadFiles`：描述符池是整体替换语义，分两次调用会出现
「先加载的协议消失、映射还在」。

## 登录/用户协议为什么在这里

`0_0 / 0_1 / 0_2 / 0_3 / 0_A / 0_B` 是既有客户端的登录与用户命令。2026-12-03 起把**必要的**这几条
（`user_messages.proto`，10 个消息、无 import）收进本工程，2026-12-30 起 `mainserver` 与
`windowbench` 也不再依赖外部 proto 目录。

- 保持 **proto2**：这些消息沿用既有客户端，字段全部 `optional`，改成 proto3 会改变字段存在性语义；
- 字段号、字段类型冻结：wire 只带字段号与类型，改名不改字节，但服务端按字段名读值，改字段名要先改监听器；
- `package` 改成 `com.zyd.game.gameserver.user`（镜像消费方），wire 不变。

## 生成链：`tools/proto-gen`（不再手写 `.ds` 与映射）

离线构建（`mvn -o`）不能有 protoc 前置，所以运行期直接读 protoc 产出的
`FileDescriptorSet`（`.ds`），用 `DynamicMessage` 读写。`.ds` 是**构建产物但必须入库**；
它和 `mapping/*.xml` 都由工具从 `.proto` 的注释标签生成。

```powershell
cd game-platform
mvn -pl tools/proto-gen install

# 生成：.ds + mapping/*.xml
mvn -q -pl tools/proto-gen dependency:build-classpath "-Dmdep.outputFile=tools/proto-gen/target/cp.txt"
$cp = "tools\proto-gen\target\classes;" + ((Get-Content tools\proto-gen\target\cp.txt) -join '')
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp $cp com.zyd.game.tools.protogen.ProtoGenMain --platform-root=.

# 只校验：仓库里的产物与 .proto 是否一致（不一致退出码 1，不写盘）
java -Dstdout.encoding=UTF-8 -Dstderr.encoding=UTF-8 -cp $cp com.zyd.game.tools.protogen.ProtoGenMain --platform-root=. --check
```

不想手工拼 classpath 时用启动脚本（`tools/proto-gen/` 下，源码树与发行包两种布局都能跑）：

```powershell
.\tools\proto-gen\proto-gen.cmd --check          # 命令行
.\tools\proto-gen\proto-gen-web.cmd              # 本地界面 http://127.0.0.1:8767/
```

网页与命令行共用同一份执行管线（`ProtoGenPipeline`）：参数、校验规则、退出码都相同，
所以不会出现「界面上说一致、命令行说不一致」。界面上「校验」不写盘，「生成」才写。

工具按顺序做四件事：

1. **校验**：单文件 `@req` / `@resp` 必须成对，`@req-oneway` 不得有回包，`@push` 不得有请求；
   跨文件同一方向不得重号（`0_A` 与 `0_a` 视为不同 cmd）。任何一条不满足都直接失败、不写盘。
2. **取注释**：调 `protoc --include_imports --include_source_info`，从 `source_code_info` 读
   「哪条注释属于哪个 message」（自己正则扫文本会把空行后的注释错认给下一个 message）。
3. **写 `.ds`**：清空 `source_code_info` 后再序列化，保证只改说明文字不会让产物变二进制。
4. **写映射**：属性顺序固定为 `cmd` / `message` / `kind` / `desc`，UTF-8 无 BOM + LF。

`protoc` 位置默认查环境变量 `PROTOC`、`D:\protoc\bin`、`PATH`，也可用 `--protoc=<路径>` 指定。
本机 `protoc 26.1` 与仓库内已有的 `.ds` 逐字节一致（2026-12-07 实测）；
运行库是 `protobuf-java 4.36.2`，满足「生成器版本不高于运行库」这条约束。

判据：同一个 `protoc` 版本重跑，`.ds` 与映射字节不变（`--check` 直接给结论）。改了 `.proto`
却忘了重生成 `.ds` 的症状是运行期 `IllegalStateException: 描述符 X 里没有字段 Y`
（`server-rpc/README.md` §4 有完整说明）；`config_handshake` 的表现是握手回包里的字段取不到
（服务端会抛 `Key NOT Exist`）。

## 协议演进：字段冻结、基线与三步切换（S3 门禁）

**规则**：已发布字段号冻结——只追加新字段；删除字段、改字段名、改号、改类型、复用已发布字段号一律拒绝。
新增 cmd 只能占用已登记且状态为「已用」的号段；新语义用新 cmd，不改旧 cmd 含义。

**基线**：`proto/baseline/field-numbers.txt`（格式 `文件路径 | message 名 | 字段名 | 字段号 | 类型`，
路径相对 `proto/`）是已发布字段号的唯一快照，由 `node scripts/gen-proto-baseline.mjs` 生成/刷新
（与校验共用同一份字段采集逻辑）。**刷新基线只在阶段三经审批后执行**（附旧发送端清零证据与删除提交）；
只追加新字段不需要刷新基线。

**校验入口**（命令行与网页共用同一份 `ProtoGenPipeline` 结论，任何一项失败禁止合入）：

- 命令行：`node scripts/check-proto-gate.mjs`（等价于 `ProtoGenMain --check`）；
- 网页：`proto-gen-web.cmd` 的「校验」按钮（`/api/check`）；
- 校验内容：`@req` / `@resp` / `@req-oneway` / `@push` 成对、跨文件 cmd 重号、字段号基线、cmd 号段表登记、
  磁盘上的 `.ds` 与 `mapping/*.xml` 与 `.proto` 一致。

### 三步切换（滚动重启期间的协议变更）

| 阶段 | 内容 | 允许的操作 |
|---|---|---|
| 阶段一 | 接收端先支持双版本（旧字段给默认值，新字段可选），全量上线 | 只追加新字段 / 新 cmd；不改已有字段号、类型、名称语义；不删字段 |
| 阶段二 | 发送端切换到新格式（此时所有接收端已兼容） | 发送端开始填新字段 / 发新 cmd |
| 阶段三 | 确认全量旧发送端消失后清理兼容代码 | 才可删除旧字段兼容分支与旧 cmd 接收逻辑；字段号永不复用，并刷新基线（经审批） |

内部 RPC / purpose 走两端同版本原子切换，不建双版本接收端；三步切换只用于对外客户端协议。

### PR 兼容证明检查单（涉及 `.proto` 的改动必填）

1. 改动类型：新增字段 / 新增 cmd / 清理兼容（三选一）；
2. 对应阶段与全量上线证据（阶段二要求阶段一已全量；阶段三要求旧发送端清零）；
3. 字段号 / cmd 未复用、未改类型、未改语义的声明；
4. `protoc` 产物已重生成，`node scripts/check-proto-gate.mjs`（`--check`）与相关 `ProtoContractTest` 已通过。

## 约定

- 字段号冻结：滚动重启期间新旧版本会并存，改号等于改线格式（基线、门禁与三步切换见上节「协议演进」）。
- 这些协议**只对内**（本工程模块之间），不承诺跨语言 / 跨版本兼容，见 `server-rpc/README.md` §1。
- 新增协议面时：按消费方 Java 包建目录、`package` 同名；产物按上面两条判据选位置；在消费模块的
  README 里登记。
- **cmd 号段分配（2026-12-17 定）：一个大功能占一个第一段，不吝啬。** cmd 一旦发布就冻结
  （改号等于改线格式），所以第一段整体划给一个业务面，段内再按功能细分：

  | 第一段   | 归属                                                   | 状态                                                     |
  |----------|--------------------------------------------------------|----------------------------------------------------------|
  | `0_*`    | 既有客户端登录 / 用户命令（`0_0/0_1/0_2/0_3/0_A/0_B`） | 已用，冻结                                               |
  | `1_*`    | 大厅 / 会话周边（房间列表、玩家资料入口）              | 预留                                                     |
  | `2_*`    | 通用房间框架（`gameserver/module/room/room.proto`）    | 已用（`2_0`–`2_6` 上行、`2_100`–`2_104` / `2_200` 推送） |
  | `3_*`    | 斗地主（`gameserver/module/doudizhu/doudizhu.proto`）  | 已用（`3_0`–`3_3` 上行、`3_100`–`3_103` / `3_200` 推送） |
  | `4_*`    | 预留：第二款棋牌                                       | 未分配                                                   |
  | `5_*`    | 预留：好友 / 邀请 / 聊天                               | 未分配                                                   |
  | `6_*`    | 预留：观战 / 回放 / 战绩                               | 未分配                                                   |
  | `7_*`    | 预留：赛事 / 活动                                      | 未分配                                                   |
  | `8_*`    | 预留：GM / 调试                                        | 未分配                                                   |
  | `9_*`    | 预留：内部试验                                         | 未分配                                                   |
  | `90_1_*` | 配置握手（`90_1_0`）                                   | 已用，冻结（历史号段）                                   |
  | `90_2_*` | 邮箱（`90_2_0/1/2`）                                   | 已用，冻结（历史号段）                                   |

  段内区间：`0–99` 上行请求（`@req`/`@resp` 同号成对）、`100–199` 下行推送（`@push`）、
  `200–299` 通知与错误明细、`300–899` 该业务面后续扩展、`900–999` 调试 / GM，不对外发布。
  新增第一段前先更新本表；`--check` 负责跨文件重号校验。
- **已登记的业务段明细（2026-12-26 同步，以 `.proto` 里的 `@req/@resp/@push` 为准）**：

  | cmd     | 消息                          | 说明                                                    |
  |---------|-------------------------------|---------------------------------------------------------|
  | `2_0`   | `CreateRoomReq/Resp`          | 建房（房主占 0 号座）                                   |
  | `2_1`   | `JoinRoomReq/Resp`            | 加入 / 重连（幂等；本地无此桌时由游戏服转跨服房间）     |
  | `2_2`   | `LeaveRoomReq/Resp`           | 离开房间                                                |
  | `2_3`   | `ReadyReq/Resp`               | 准备 / 取消准备                                         |
  | `2_4`   | `NextRoundReq/Resp`           | 再来一局投票                                            |
  | `2_5`   | `MatchReq/Resp`               | 快速匹配（跨服 Redis ZSET 队列）                        |
  | `2_6`   | `MatchCancelReq/Resp`         | 取消匹配（幂等）                                        |
  | `2_100` | `RoomStateNotify`（push）     | 房间全量状态（逐观察者投影，`gameView` 为游戏视图字节） |
  | `2_101` | `SettlementNotify`（push）    | 本局结算                                                |
  | `2_102` | `RoomDismissedNotify`（push） | 房间解散                                                |
  | `2_103` | `MatchResultNotify`（push）   | 匹配结果（`roomId/route`）                              |
  | `2_104` | `MatchAckNotify`（push）      | 匹配确认 / 等待回执                                     |
  | `2_200` | `RoomErrorNotify`（push）     | 房间错误（`RoomResultConst`）                           |
  | `3_0`   | `BidReq/Resp`                 | 叫分（0 = 不叫）                                        |
  | `3_1`   | `PlayReq/Resp`                | 出牌                                                    |
  | `3_2`   | `PassReq/Resp`                | 过牌                                                    |
  | `3_3`   | `HintReq/Resp`                | 提示（最小可压牌）                                      |
  | `3_100` | `DealNotify`（push）          | 发牌（仅本人手牌）                                      |
  | `3_101` | `TurnNotify`（push）          | 轮到谁                                                  |
  | `3_102` | `PlayedNotify`（push）        | 某玩家出牌 / 过牌                                       |
  | `3_103` | `TrusteeNotify`（push）       | 托管状态变化                                            |
  | `3_200` | `DdzErrorNotify`（push）      | 游戏错误（只发本人）                                    |

  跨服匹配 / 结算 / 房间票据的 gRPC 契约在 `server-rpc`（`MatchCalls` / `RoomCalls` /
  `SettlementCalls`），不在 CmdPb 段内，见 `server-rpc/README.md`。
- `user/mail/` 的三条是**玩家侧**命令，改它们等于改线上契约：`MailProtoContractTest`（`mainserver`）
  把「cmd 常量 ↔ 映射表 ↔ `.ds` 的字段名与字段号」三份真相钉在一起 ——
  改了 `.proto` 忘记重跑 `protoc`、或改了 cmd 常量忘记改映射表，这条用例会红。
