# proto —— platform 自有协议定义的单一出处

本目录放**作者自有**的 `.proto`。2026-11-18 从 `server-rpc/src/main/proto/` 挪到这里，
目的是让协议定义与消费它的模块分开：一份协议可能被多个模块消费，放在某个模块里，
第二个消费方出现时就必然多出一份拷贝，而两份拷贝迟早会漂移（改了一份、`.ds` 用的是另一份）。

**仓库根的 `proto/` 与本目录无关**：那是外部工程（pjc5）的 SVN 检出，不属于 `platform/`，
也不在 AGPL-3.0 的许可范围内。本目录里的文件才是本工程自己的定义。

## 文件清单

| 文件 | 消费方 | 产出的描述符 |
|---|---|---|
| `warzone.proto` | `server-rpc`（战区查询 + 发布，两个 service） | `server-rpc/src/main/resources/rpc/warzone/warzone.ds` |
| `peer.proto` | `server-rpc`（通用互调：操作名 + 上下文 + 字节负载） | `server-rpc/src/main/resources/rpc/peer/peer.ds` |

## 生成链：`.proto` 在这里，`.ds` 在消费模块里

Java 侧**不生成 message 类**：离线构建（`mvn -o`）不能有 protoc 前置，所以运行期直接读
protoc 产出的 `FileDescriptorSet`（`.ds`），用 `DynamicMessage` 读写。
`.ds` 是**构建产物但必须入库**，放在消费模块的 `src/main/resources/` 下。

重生成命令在**消费模块的目录**里执行（`--proto_path` 指回本目录）：

```powershell
# 在 platform/server-rpc 下执行
D:\protoc\bin\protoc.exe --proto_path=../proto --include_imports `
    --descriptor_set_out=src/main/resources/rpc/warzone/warzone.ds warzone.proto

D:\protoc\bin\protoc.exe --proto_path=../proto --include_imports `
    --descriptor_set_out=src/main/resources/rpc/peer/peer.ds peer.proto
```

判据：同一条命令重跑，`.ds` 字节不变。改了 `.proto` 却忘了重生成 `.ds` 的症状是运行期
`IllegalStateException: 描述符 X 里没有字段 Y`（`server-rpc/README.md` §4 有完整说明）。

## 约定

- 字段号冻结：滚动重启期间新旧版本会并存，改号等于改线格式。
- 这些协议**只对内**（本工程模块之间），不承诺跨语言 / 跨版本兼容，见 `server-rpc/README.md` §1。
- 新增协议面时：`.proto` 放本目录，`.ds` 放消费模块，消费模块的 README 里登记这两条路径。
