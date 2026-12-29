# config-studio 发行包

导表页面的独立运行包：把 **Luban 工程**（`luban.conf` + `Defines/` + `Data/*.xlsx`）里的 Excel
导出成服务端读的内容表（`*_tb<表名>.json` + `manifest.jsonl`），并可直接**发布到开发环境**
（把整份产物原子替换到 `-PublishDir` 指定的目录，见下文）。
**不需要 Maven，不需要源码**，需要 JDK 25+ 与外部工具 **Luban**。

## 三步上手

1. **解压**到任意目录（路径里最好不要有空格和中文；脚本对空格是支持的，但省掉这类问题）。
2. **把 Luban 工程放进 `export\`**：一个含 `luban.conf` 的目录（例如 `export\luban\`，
   里面是 `luban.conf` / `Defines\` / `Data\`）。脚本与页面按「有没有 `luban.conf`」识别工程根，
   选它的上级或下级也能认出来。
   （也可以跳过这步，启动后在页面里点「选择…」挑任意工程目录。）
3. **提供 Luban 可执行文件**：设环境变量 `LUBAN_EXE`（指向 `Luban.exe`）或 `LUBAN_HOME`
   （其下有 `Luban\Luban.exe`）。**Luban 不随仓库/发行包交付** —— 它是外部工具，缺了会在导出时
   明确报错，不会静默产出空表。
4. **双击 `bin\start-config-studio.cmd`**，浏览器会打开 <http://127.0.0.1:8765/>。

关掉：在启动窗口按 `Ctrl+C`。

## 需要 JDK 25+

脚本自己找：先看 `JAVA_HOME`，再看 `%USERPROFILE%\.jdks`、`C:\Program Files\Java` 等常见位置，
优先选正好 25 的版本。都找不到时它会列出探测到的 JDK 并退出 —— 用参数指定即可：

```powershell
bin\start-config-studio.cmd -JavaHome "C:\Users\you\.jdks\ms-25.0.4.1"
```

## 产物写到哪

**不用填**：由工程根推导 —— 向上找到名为 `export` 的目录，产物落在它同级的
`common_conf\server\`（本包里就是 `<包>\common_conf\server\`）；找不到 `export` 锚点时落在所选目录下。
规则与理由见仓库的 `docs/reference/config-strategy.md` §11。

「发布到开发环境」是另一件事：把上面这份产物**整份原子替换**到你用 `-PublishDir` 指的目录
（开发服 `-Dcom.zyd.game.configDir` 指向它），失败时保留旧目录 —— 不会出现「一半新一半旧」。

## 常用参数

| 参数 | 说明 |
|---|---|
| `-Port 9000` | 换端口（默认 8765，与 gm 的 17000 错开） |
| `-Root <目录>` | 换 Luban 工程根（含 `luban.conf` 的目录；页面里也能选） |
| `-NoBrowser` | 不自动开浏览器 |
| `-JavaHome <JDK 目录>` | 显式指定 JDK 25+ |
| `-PublishDir <目录>` | **开发环境发布目录**：页面上的「发布到开发环境」把整份产物原子替换到这里（也可用环境变量 `CONFIG_STUDIO_PUBLISH_DIR`）；不配时该按钮会明确报错 |

也接受 Java 风格写法：`--port=9000`、`--root=<目录>`、`--no-browser`。

## 记住用过的目录

页面下拉框保留最近用过的 Luban 工程目录（最多 10 个，最近用的排最前），存在
`%USERPROFILE%\.config-studio\roots.json` —— 关掉服务再开不用重选。

## 这个包是怎么来的

`mvn package` 在 `tools/config-export/target/` 下产出 `config-export-1.0.0-deploy/`（目录）、
`.zip` 与 `.tar.gz`，布局见 `src/main/assembly/assembly.xml`。页面资源（`studio/`）由
`frontend-maven-plugin` 在 Maven 构建期生成（构建机需要 node/网络），**解压使用这个包不需要 node**。
