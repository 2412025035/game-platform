# config-studio 发行包

导表页面的独立运行包：校验 Excel（`*.table.xml` 描述符）并导出服务端读的 `.jsonl`。
**不需要 Maven，不需要源码**，只需要 JDK 25+。

## 三步上手

1. **解压**到任意目录（路径里最好不要有空格和中文；脚本对空格是支持的，但省掉这类问题）。
2. **把工作簿与描述符放进 `export\`**：一个工作簿（`.xlsx`）与它的 `*.table.xml` 放同一个目录，
   例如 `export\物品\物品表.xlsx` + `export\物品\item.prop.table.xml`。
   （也可以跳过这步，启动后在页面里点「选择…」挑任意目录。）
3. **双击 `bin\start-config-studio.cmd`**，浏览器会打开 <http://127.0.0.1:8765/>。

关掉：在启动窗口按 `Ctrl+C`。

## 需要 JDK 25+

脚本自己找：先看 `JAVA_HOME`，再看 `%USERPROFILE%\.jdks`、`C:\Program Files\Java` 等常见位置，
优先选正好 25 的版本。都找不到时它会列出探测到的 JDK 并退出 —— 用参数指定即可：

```powershell
bin\start-config-studio.cmd -JavaHome "C:\Users\you\.jdks\ms-25.0.4.1"
```

## 产物写到哪

**不用填**：由描述符根推导 —— `export\` 的同级 `common_conf\`（本包里就是 `<包>\common_conf\`）。
规则与理由见仓库的 `platform/docs/config-strategy.md` §11。

## 常用参数

| 参数 | 说明 |
|---|---|
| `-Port 9000` | 换端口（默认 8765，与 gm 的 17000 错开） |
| `-Root <目录>` | 换描述符根（页面里也能选） |
| `-NoBrowser` | 不自动开浏览器 |
| `-JavaHome <JDK 目录>` | 显式指定 JDK 25+ |
| `-PublishDir <目录>` | **开发环境发布目录**：页面上的「发布到开发环境」把它作为目标（也可用环境变量 `CONFIG_STUDIO_PUBLISH_DIR`）；不配时该按钮会明确报错 |

也接受 Java 风格写法：`--port=9000`、`--root=<目录>`、`--no-browser`。

## 记住用过的目录

页面下拉框保留最近用过的描述符目录（最多 10 个，最近用的排最前），存在
`%USERPROFILE%\.config-studio\roots.json` —— 关掉服务再开不用重选。

## 这个包是怎么来的

`mvn package` 在 `tools/config-export/target/` 下产出 `config-export-1.0.0-deploy/`（目录）、
`.zip` 与 `.tar.gz`，布局见 `src/main/assembly/assembly.xml`。页面资源（`studio/`）是
提交进仓库的构建产物，打这个包不需要 node。
