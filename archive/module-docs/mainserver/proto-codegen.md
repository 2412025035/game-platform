# proto 代码生成链：可行性结论与三种落地方式

> **历史归档（2026-12-29）**：本文是 2026-10-29/11-02 的可行性验证记录。当前仓库已使用自有 `proto/`（见 `proto/README.md`）与 `tools/proto-gen`，`protobuf-java` 已为 4.36.2；下文 `protobuf-java 3.21.12`、描述符来自外部工程 `target/`、平台无生成链等均为当时事实，现行口径以 `proto/README.md` 与 `docs/current/decisions.md` 为准。
>
> 结论先行：**生成链本身可行且已验证**（字节级等价），真正的阻塞点不是工具，而是
> ① 工具链版本必须与运行库对齐（现为 `protobuf-java 3.21.12`，2026-11-02 起；见 §2.3 的订正）；② 描述符来源是别的工程的 `target/`；
> ③ 生成物是产品协议派生代码，**不应入库**（T06 的授权前提）。

## 一、现状

| 项 | 事实 |
|---|---|
| 运行期协议 | 引擎**按描述符动态解析**，不依赖生成的 Java 类 |
| 描述符 | `proto_desc_set/pjc5/cs/<域>/*.ds`（每个是 `FileDescriptorSet`）+ `proto_mapping.{json,xml}` |
| 描述符来源 | 原工程 `server/pjc5-mainserver/target/pjc5-mainserver-1.0.0-assembly/mainserver/proto` —— **`mvn clean` 就没了** |
| 平台侧生成链 | 无 |
| 探针怎么做 | `ops-toolkit/LoginClient` **手写** protobuf 线格式（3 个字段），绕开生成链 |

手写不是错误，但它是**绕过**：每加一条要测的消息就得再手写一遍编解码，没有类型安全，
也没有「生成物与服务端一致」的证据。

## 二、已验证的事实（2026-10-29，命令与结果都在 `platform-results/2026-10-29_proto-codegen/`）

### 2.1 描述符可读、字段号与手写解析一致

```
protoc --decode=google.protobuf.FileDescriptorSet --proto_path=D:\protoc\include \
       D:\protoc\include\google\protobuf\descriptor.proto < ...\user_messages.ds
```

得到 `name: "pjc5/cs/user/user_messages.proto"`、`package: "pjc5.cs.user"`，含两个消息：

| 消息 | 字段（号） |
|---|---|
| `TestLoginRequest` | `account(1)` / `zoneId(2)` / `clientVersion(3)` |
| `TestLoginResponse` | `resultConst(1)` / `resultMsg(2)` / `rqstMsgSeed(10)` / `userId(11)` / … |

`LoginClient` 手写的就是 `account/zoneId/clientVersion` 与 `resultConst/resultMsg/userId` —— **字段号完全对上**。

### 2.2 `--descriptor_set_in` 能直接生成（不需要 `.proto` 源码）

```
protoc --descriptor_set_in=<user_messages.ds> --java_out=<dir> pjc5/cs/user/user_messages.proto
```

2 KB 的描述符 → 366–382 KB 的 `UserMessages.java`（含 builder 与 descriptor 机制）。

### 2.3 版本必须对齐 —— 这是真正的坑

| protoc | 生成 | 用 `protobuf-java 3.10.0` 编译 |
|---|---|---|
| 系统里的 **26.1** | 成功 | **失败**：`找不到符号 com.google.protobuf.RuntimeVersion`（该类 3.26+ 才有） |
| **3.10.0** | 成功 | **成功**（`javac` 退出码 0） |

protoc 的生成代码要求运行库**不低于**它的版本。

> **2026-11-02 订正**：平台运行库已从 `3.10.0` 升到 **`3.21.12`**（DEP02 第一组，
> 见 `platform-refactor-plan-11-dependency-upgrade.md` §11.3.1 与 `platform-results/2026-11-02_DEP02/landing.md`）。
> 因此现在有两条都成立的路：
> - **继续用 protoc 3.10.0 生成**（现有生成物就是它产的）：运行库 3.21.12 ≥ 3.10.0，属受支持方向，
>   线格式实测未变（`CmdPbWireFormatTest` / `PbCodecTest` / `EngineWireCompatibilityTest` 全绿）；
> - **重新生成时用 protoc 3.21.12**：与本工程的运行库完全对齐，省掉「生成器比运行库旧」的解释成本。
>
> 但**仍然不能用系统里的 protoc 26.1**：它要求运行库 ≥ 3.26（`RuntimeVersion` 那个类），
> 3.21.12 上编译失败 —— 这条判据没变。

protoc 3.10.0 的可执行文件在 Maven 中央：
`com.google.protobuf:protoc:3.10.0:exe:windows-x86_64`（3.6 MB，实测可下载）；
3.21.12 同坐标换版本号即可。

### 2.4 生成物与手写编码**逐字节相同**

用生成的 `TestLoginRequest` 编码 `account=probe_account, zoneId=18, clientVersion=probe-1.0`：

```
len=28  hex=0A 0D 70 72 6F 62 65 5F 61 63 63 6F 75 6E 74 10 12 1A 09 70 72 6F 62 65 2D 31 2E 30
```

解出来是 `field1="probe_account"`、`field2=18`、`field3="probe-1.0"` —— 与 `LoginClient`
手写的字节**完全一致**。所以生成物可以<b>直接替换</b>手写编解码，不是「另起一套」。

## 三、三种落地方式

| 方案 | 做法 | 代价 | 适用 |
|---|---|---|---|
| **A 继续不生成**（现状） | 运行期动态描述符 + 探针手写 | 每加一条消息就要手写编解码；无类型安全；「与服务端一致」只能靠人工比对 | 只要探针能跑通，就够用 |
| **B 构建期生成到 `target/`** | `protoc 3.10.0 --descriptor_set_in=... --java_out=target/generated-sources/proto` + `build-helper` 加源根 | 构建前置多一个 protoc 二进制（可用 Maven 中央的 `protoc:3.10.0:exe:windows-x86_64`）；**离线构建会失败**（本仓库现在全靠 `-o`） | 需要写**类型安全**的测试客户端 / 用例时 |
| **C 生成物入库** | 把 `UserMessages.java` 提交进仓库 | 能离线构建，但**是产品协议派生代码** —— T06 明确「19 个外部构件全无许可文件，替换完成前产物不可对外分发」，再把派生代码入库会加重这个问题 | **不建议** |

## 四、建议

1. **短期维持 A**：探针手写只覆盖登录一条消息，成本可控；把结论（字段号一致、字节一致）
   留在本文档，避免下一个人重做一遍验证。
2. **需要类型安全时走 B，不碰 C**：生成到 `target/`，产物只在构建机；`protoc` 版本必须与
   `protobuf-java` 一致（当前 **3.21.12**，2026-11-02 起），**这条要写进 pom 注释**，否则升 protobuf-java 时会静默生成不兼容代码。
3. **真正的阻塞点是描述符来源**（`mvn clean` 会丢）：这属于 T07「结构 / 独立构建 / 交付」——
   要么由部署方在 `./config/` 提供（生产本来就是这样），要么在构建时从原工程导出并校验。
   在这一步之前，任何生成链都建立在「别的工程的 target 目录」上。

## 五、失效条件

- 若把 `protobuf-java` 升到 ≥3.26，系统里的 `protoc 26.1` 就能直接用，§2.3 的「不能用 26.1」才作废；
  但升级本身要重跑引擎的字节级线格式用例。
- 若产品后续改由本工程维护 `.proto` 源码（而不是消费描述符），§二 的 `--descriptor_set_in`
  路线就退化成常规的 `--proto_path` 生成，本文档的「描述符来源」问题随之消失。
