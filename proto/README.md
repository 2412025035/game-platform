# proto —— platform 自有协议定义的单一出处

本目录放**作者自有**的 `.proto` 与它们的构建产物（`.ds`、cmd 映射 `.xml`）。
目的是让协议定义与消费它的模块分开：一份协议可能被多个模块消费，放在某个模块里，
第二个消费方出现时就必然多出一份拷贝，而两份拷贝迟早会漂移（改了一份、`.ds` 用的是另一份）。

**仓库根的 `proto/` 与本目录无关**：那是外部工程（pjc5）的检出，不属于 `platform/`，
也不在 AGPL-3.0 的许可范围内。本目录里的文件才是本工程自己的定义。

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

## 运行期怎么加载

引擎的 `CmdPbMessageHandler` 只认两个系统属性，两个都是 `;` 分隔的多路径：

- `com.zyd.game.engine.protoDescSetPath`：目录递归扫 `.ds`；
- `com.zyd.game.engine.protoMappingPath`：目录递归扫 `.xml`。

因为两个池都递归、按扩展名过滤，**两个键都指向 `platform/proto` 根即可**一次读到全部协议面：

```
-Dcom.zyd.game.engine.protoDescSetPath=platform/proto
-Dcom.zyd.game.engine.protoMappingPath=platform/proto
```

`mainserver` 的 `msConfig.xml` 里 `ProtoDescSetPath` / `ProtoMappingPath` 就是这么配的
（相对路径按仓库根解析），IDE 里零参数即可起。探针用 `--proto-root`（外部协议根，含
`proto_desc_set/` 与 `proto_mapping/`）+ `--extra-proto=`（自有协议面目录，可多个，`;` 分隔）。

两个路径必须**一次性**交给同一次 `loadFiles`：描述符池是整体替换语义，分两次调用会出现
「先加载的协议消失、映射还在」。

## 登录/用户协议为什么在这里

`0_0 / 0_1 / 0_2 / 0_3 / 0_A / 0_B` 是既有客户端的登录与用户命令。它们的定义原先只在外部工程
的 `proto_mapping.xml` 与 `.ds` 里，服务端要从外部目录读取。2026-12-03 起把**必要的**这几条
（`user_messages.proto`，10 个消息、无 import）收进本工程，`mainserver` 不再依赖外部 proto 目录。

- 保持 **proto2**：这些消息沿用既有客户端，字段全部 `optional`，改成 proto3 会改变字段存在性语义；
- 字段号、字段类型冻结：wire 只带字段号与类型，改名不改字节，但服务端按字段名读值，改字段名要先改监听器；
- `package` 改成 `com.zyd.game.gameserver.user`（镜像消费方），wire 不变。

## 生成链：Java 侧不生成 message 类

离线构建（`mvn -o`）不能有 protoc 前置，所以运行期直接读 protoc 产出的
`FileDescriptorSet`（`.ds`），用 `DynamicMessage` 读写。`.ds` 是**构建产物但必须入库**。

重生成命令（`--proto_path` 指到该协议面目录，描述符里记录的文件名才是
`user_messages.proto` / `mail.proto` / `config_handshake.proto`，与映射表的 `file` 属性一致）：

```powershell
# 在 platform/proto 下执行
D:\protoc\bin\protoc.exe --proto_path=com/zyd/game/gameserver/user --include_imports `
    --descriptor_set_out=com/zyd/game/gameserver/user/ds/user_messages.ds user_messages.proto

D:\protoc\bin\protoc.exe --proto_path=com/zyd/game/gameserver/user/mail --include_imports `
    --descriptor_set_out=com/zyd/game/gameserver/user/mail/ds/mail.ds mail.proto

D:\protoc\bin\protoc.exe --proto_path=com/zyd/game/gameserver/module/activity --include_imports `
    --descriptor_set_out=com/zyd/game/gameserver/module/activity/ds/config_handshake.ds config_handshake.proto
```

判据：同一条命令、同一个 protoc 版本重跑，`.ds` 字节不变。改了 `.proto` 却忘了重生成 `.ds`
的症状是运行期 `IllegalStateException: 描述符 X 里没有字段 Y`（`server-rpc/README.md` §4 有完整说明）；
`config_handshake` 的表现是握手回包里的字段取不到（服务端会抛 `Key NOT Exist`）。

## 约定

- 字段号冻结：滚动重启期间新旧版本会并存，改号等于改线格式。
- 这些协议**只对内**（本工程模块之间），不承诺跨语言 / 跨版本兼容，见 `server-rpc/README.md` §1。
- 新增协议面时：按消费方 Java 包建目录、`package` 同名；产物按上面两条判据选位置；在消费模块的
  README 里登记。新增的 cmd 号要避开外部映射已用段（`90_*` 实测在外部映射里 0 条，是本工程自留段：
  `90_1_0` = 配置握手，`90_2_0/1/2` = 邮箱列表/标记已读/领取；`0_*` = 登录/用户）。
- `user/mail/` 的三条是**玩家侧**命令，改它们等于改线上契约：`MailProtoContractTest`（`mainserver`）
  把「cmd 常量 ↔ 映射表 ↔ `.ds` 的字段名与字段号」三份真相钉在一起 ——
  改了 `.proto` 忘记重跑 `protoc`、或改了 cmd 常量忘记改映射表，这条用例会红。
