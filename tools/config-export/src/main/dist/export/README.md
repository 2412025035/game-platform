# 描述符根（工作簿 + 描述符）

把要导出的工作簿（`.xlsx`）与它的描述符（`*.table.xml`）**放在同一个目录**，例如：

```
export/
  物品/
    物品表.xlsx
    item.prop.table.xml
```

- 产物写到**与 `export` 同级**的 `common_conf/`（本包里是 `<包>\common_conf\`），由工具推导，不用填；
- 也可以不在本目录放东西：启动后在页面里点「选择…」挑任意目录（页面会记住用过的目录）；
- 目录与描述符的写法见仓库 `platform/export/README.md`。
