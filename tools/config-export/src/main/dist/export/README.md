# Luban 工程根（可选）

把一个 **Luban 工程**放进本目录即可，页面与脚本按「目录里有没有 `luban.conf`」识别工程根：

```
export/
  luban/
    luban.conf      # 导表目标 / 分组 / 代码与数据输出
    Defines/        # 表结构（bean 与表定义）
    Data/           # 工作簿（*.xlsx）
    Templates/      # 代码模板（java-json）
```

本仓库自带的工程在 `platform/export/luban/`，可以直接拷进来，或启动后在页面里点「选择…」指过去。

- 产物写到**与 `export` 同级**的 `common_conf/server/`（本包里是 `<包>\common_conf\server\`），由工具推导，不用填；
- Luban 是**外部工具**：设 `LUBAN_EXE`（指向 `Luban.exe`）或 `LUBAN_HOME`（其下有 `Luban\Luban.exe`），
  缺了会在导出时明确报错；
- 工程结构与表定义的写法见仓库 `platform/export/luban/README.md`。