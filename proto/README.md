# proto —— platform 自有协议定义的单一出处

本目录放**作者自有**的 `.proto`。2026-11-18 从 `server-rpc/src/main/proto/` 挪到这里，
目的是让协议定义与消费它的模块分开：一份协议可能被多个模块消费，放在某个模块里，
第二个消费方出现时就必然多出一份拷贝，而两份拷贝迟早会漂移（改了一份、`.ds` 用的是另一份）。

**仓库根的 `proto/` 与本目录无关**：那是外部工程（pjc5）的 SVN 检出，不属于 `platform/`，
也不在 AGPL-3.0 的许可范围内。本目录里的文件才是本工程自己的定义。

## 目录规则（2026-11-23 定）

**一个协议面 = 一个目录**，目录名与协议文件名同口径（`snake_case`）。不再把不同协议的
`.proto` 平铺在根下 —— 平铺的后果是「这个 `.ds` 是给谁的、和哪个 `.proto` 配对」只能靠 README 记，
而 README 会漂移；目录结构本身就能回答。

```
proto/
├── README.md
├── warzone/
│   └── warzone.proto                     # 定义（.ds 在 server-rpc 里）
├── peer/
│   └── peer.proto                        # 定义（.ds 在 server-rpc 里）
├── config_handshake/
│   ├── config_handshake.proto            # 定义
│   ├── ds/config_handshake.ds            # 产物：多方共用，故留在协议目录里
│   └── mapping/config_handshake.xml      # 产物：引擎 CmdPb 的 cmd → 消息映射
└── mail/
    ├── mail.proto                        # 定义（玩家侧：列表 / 标记已读 / 领取）
    ├── ds/mail.ds
    └── mapping/mail.xml
```

两条摆放判据：

- **产物跟着「唯一消费模块」走**：`warzone` / `peer` 只被 `server-rpc` 消费，所以 `.ds` 放
  `server-rpc/src/main/resources/rpc/<面>/`，跟着那个 jar 发布；
- **产物留在协议目录，当且仅当它被多个消费方共用**：`config_handshake` 的 `.ds` 同时给
  服务端（`mainserver`）与 mock 客户端（`ConfigHandshakeClient`，可独立进程）用，放任何一边
  都会让另一边去「借」，于是留在 `config_handshake/` 下。

**`config_handshake/` 与 `mail/` 是可直接交给引擎的目录**：引擎的两个 `-D` 各取它下面的 `ds/` 与
`mapping/`（见 `OwnEngineWorkDir.applySystemProperties` 与探针的 `--extra-proto=`），
所以「一个协议面一个目录」同时也是运行期的加载单元。多个协议面用 `;` 分隔：

```
-Dcom.zyd.game.engine.protoDescSetPath=<外部>/proto_desc_set;<...>/proto/config_handshake/ds;<...>/proto/mail/ds
-Dcom.zyd.game.engine.protoMappingPath=<外部>/proto_mapping;<...>/proto/config_handshake/mapping;<...>/proto/mail/mapping
```

两个路径必须**一次性**交给同一次 `loadFiles`（描述符池是整体替换语义，见 `CmdPbMessageHandler`）。
探针的 `--extra-proto=` 支持 `;` 分隔多个目录（2026-11-30 起），只有一个协议面时照旧写一个路径。

## 文件清单

| 协议面 | 定义 | 消费方 | 产物 |
|---|---|---|---|
| 战区 | `warzone/warzone.proto` | `server-rpc`（查询 + 发布，两个 service） | `server-rpc/src/main/resources/rpc/warzone/warzone.ds` |
| 互调 | `peer/peer.proto` | `server-rpc`（操作名 + 上下文 + 字节负载） | `server-rpc/src/main/resources/rpc/peer/peer.ds` |
| 配置握手 | `config_handshake/config_handshake.proto` | `mainserver` 服务端 + `ConfigHandshakeClient` | `config_handshake/ds/config_handshake.ds` + `config_handshake/mapping/config_handshake.xml` |
| 玩家邮箱 | `mail/mail.proto` | `mainserver`（`MailListeners`）+ 游戏客户端（外部工程） | `mail/ds/mail.ds` + `mail/mapping/mail.xml` |

## 生成链：Java 侧不生成 message 类

离线构建（`mvn -o`）不能有 protoc 前置，所以运行期直接读 protoc 产出的
`FileDescriptorSet`（`.ds`），用 `DynamicMessage` 读写。`.ds` 是**构建产物但必须入库**。

重生成命令（**`--proto_path` 指到该协议面的目录**，这样描述符里记录的相对文件名仍是
`warzone.proto` / `config_handshake.proto`，与映射表的 `file` 属性、以及历史 `.ds` 保持一致）：

```powershell
# 在 platform/server-rpc 下执行（产物写回本模块）
D:\protoc\bin\protoc.exe --proto_path=../proto/warzone --include_imports `
    --descriptor_set_out=src/main/resources/rpc/warzone/warzone.ds warzone.proto

D:\protoc\bin\protoc.exe --proto_path=../proto/peer --include_imports `
    --descriptor_set_out=src/main/resources/rpc/peer/peer.ds peer.proto

# 在 platform/proto 下执行（config_handshake：产物与定义同目录）
D:\protoc\bin\protoc.exe --proto_path=config_handshake --include_imports `
    --descriptor_set_out=config_handshake/ds/config_handshake.ds config_handshake.proto

# 同上（mail：玩家邮箱的三条命令）
D:\protoc\bin\protoc.exe --proto_path=mail --include_imports `
    --descriptor_set_out=mail/ds/mail.ds mail.proto
```

判据：同一条命令重跑，`.ds` 字节不变（2026-11-23 目录整理时三份都实测字节一致：
`config_handshake.ds` = `15BEAC6F…`、`warzone.ds` = `6621B418…`、`peer.ds` = `A3C8F233…`）。
改了 `.proto` 却忘了重生成 `.ds` 的症状是运行期 `IllegalStateException: 描述符 X 里没有字段 Y`
（`server-rpc/README.md` §4 有完整说明）；`config_handshake` 的表现是握手回包里的字段取不到
（服务端会抛 `Key NOT Exist`）。

## 约定

- 字段号冻结：滚动重启期间新旧版本会并存，改号等于改线格式。
- 这些协议**只对内**（本工程模块之间），不承诺跨语言 / 跨版本兼容，见 `server-rpc/README.md` §1。
- 新增协议面时：建一个同名目录放 `.proto`；产物按上面两条判据选位置；在消费模块的 README 里登记。
  新增的 cmd 号要避开外部映射已用段（`90_*` 实测在外部映射里 0 条，是本工程自留段：
  `90_1_0` = 配置握手，`90_2_0/1/2` = 邮箱列表/标记已读/领取）。
- `mail/` 的三条是**玩家侧**命令，改它们等于改线上契约：`MailProtoContractTest`（`mainserver`）
  把「cmd 常量 ↔ 映射表 ↔ `.ds` 的字段名与字段号」三份真相钉在一起 ——
  改了 `.proto` 忘记重跑 `protoc`、或改了 cmd 常量忘记改映射表，这条用例会红。
