# mainserver 文档索引

> 本目录只放**现行**开发 / 部署 / 契约手册；旧引擎迁移、T0x 历史盘点和已结束实验已迁至 `archive/module-docs/mainserver/`（总索引见 `archive/module-docs/README.md`）。
> 文档状态口径见 `docs/reference/development-index.md` §1.1。

| 文档 | 用途 | 状态 |
|---|---|---|
| `mainserver/docs/own-engine-deployment.md` | 部署 mainserver（自有引擎）：入口（准备/布局/最小配置/启动判据/回滚/差异/入口唯一）；§4 可选 `-D` 拆到 `mainserver/docs/own-engine-deployment/`（`option-flags-routing.md` / `option-flags-content.md` / `option-flags-ops.md`） | 现行 |
| `mainserver/docs/result-codes.md` | 业务结果码线上契约（46 个码、已移除 id、管理通道码） | 现行 |
| `mainserver/docs/lifecycle-and-concurrency.md` | 用户 / 区服生命周期、锁顺序与并发收尾（T04 初始记录 + 后续补记） | 现行；历史验证证据已归档 |
