# proto-gen（协议产物生成器）

读 `game-platform/proto` 下 `.proto` 的注释标签，校验成对关系与 cmd 重号，产出 `.ds` 与 `mapping/*.xml`。
命令行与可视化界面共用同一套规则与退出码。

## 三步上手

1. 双击 `bin\proto-gen-web.cmd`（或命令行执行）。
2. 浏览器打开 `http://127.0.0.1:8767/`（脚本会自动打开）。
3. 先点「校验」，确认差异后再点「生成产物」。

## 命令行

```bat
rem 生成（写入 .ds 与 mapping/*.xml）
bin\proto-gen.cmd --platform-root=<game-platform 根目录>

rem 只校验，不写盘（不一致时退出码为 1）
bin\proto-gen.cmd --platform-root=<game-platform 根目录> --check
```

`--platform-root` 不传时会从当前目录向上探测「同时含 `pom.xml` 与 `proto/`」的目录；
`protoc` 依次查环境变量 `PROTOC`、`D:\protoc\bin`、`PATH`，也可用 `--protoc=<路径>` 指定。

## 环境要求

- JDK 25+（脚本会自动探测 `JAVA_HOME`、`%USERPROFILE%\.jdks` 与常见安装目录）；
- protoc（生成 `.ds` 必需）。

发行包布局下不需要 Maven；源码树布局下脚本会先 `mvn -pl :proto-gen -am install`。

## 协议怎么写

在顶层 `message` 的上一行写 `// @req <cmd> 说明`、`// @resp <cmd> 说明`、
`// @push <cmd> 说明`、`// @req-oneway <cmd> 说明`；文件头可写
`// @mapping <文件名.xml>`、`// @ds-out <相对 game-platform 根的路径>`。
完整规则与限制见 `game-platform/proto/README.md`。
