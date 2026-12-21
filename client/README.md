# 斗地主 H5 客户端（client/）

Vue 3 大厅 + PixiJS 牌桌 + 共享协议 SDK。对应计划
`docs/plans/todo/doudizhu-h5-plan-2026-12-17.md` 的 **M2（PixiJS 客户端）** 与 **M3（大厅）**。

## 一行命令

```bash
cd client
npm install
npm run dev        # http://localhost:5173，/ws 代理到本机游戏服
npm test           # 规则包 + 帧编解码的 vitest 用例
npm run build      # vue-tsc 严格检查 + vite 生产构建
```

开发期把 `/ws` 代理到 `ws://127.0.0.1:9000`（可用环境变量 `GAME_SERVER_WS` 覆盖）；
生产部署时由反向代理把同一路径转到游戏服的 WebSocket 入口（HTTPS 页面必须用 `wss://`）。

## 目录

```
client/
├─ src/
│  ├─ sdk/                共享协议层（不依赖任何游戏引擎）
│  │  ├─ frame.ts         引擎帧编解码：[4字节长度][1字节类型][消息体]，CmdPb 带/不带序号
│  │  ├─ pb.ts            protobufjs 动态解析仓库根 proto/ 原文（协议单一出处）
│  │  ├─ commands.ts      cmd 号与消息全限定名（与 mapping/*.xml 一致）
│  │  └─ connection.ts    WebSocket 长连接：分帧、心跳、指数退避重连
│  ├─ rules/              纯 TS 规则包（与服务端 doudizhu 模块同构）
│  │  ├─ cards.ts         牌编号换算、展示名、持有检查
│  │  ├─ pattern.ts       牌型识别 + 压牌比较 + 出牌校验
│  │  └─ suggest.ts       最小可压牌 / 候选建议（启发式，与服务端一致）
│  ├─ state/session.ts    会话状态（reactive）：收推送、重连后重放登录与进房
│  ├─ table/
│  │  ├─ TableView.ts     PixiJS 牌桌渲染（纯展示 + 选牌输入）
│  │  └─ useTable.ts      牌桌状态投影与操作
│  ├─ views/
│  │  ├─ LobbyPage.vue    连接 / 登录 / 建房 / 加入
│  │  └─ TablePage.vue    牌桌页面（Pixi 画布 + DOM 按钮/倒计时/结算弹窗）
│  └─ App.vue             没有房间 → 大厅；有房间 → 牌桌
└─ test/                  vitest：rules.test.ts（规则向量）、frame.test.ts（线格式）
```

## 设计要点

- **协议单一出处**：客户端不维护生成代码，直接用 `proto/` 下的 `.proto` 原文，由 protobufjs 在浏览器里解析。
  协议改了，客户端下次构建自动跟上。
- **权威在服务端**：客户端规则包只用于按钮可用性与选牌提示；每一次出牌仍由服务端判定，
  错误通过 `3_200 DdzErrorNotify` 回到界面。
- **重连无会话恢复协议**：断线后重新登录（`0_1 reconnect=true`）再幂等地 `2_1` 进房，
  服务端用 `2_100` 全量下发局面（含 `gameView` 编码的 `DdzView`），这是唯一的恢复路径。
- **两端同构校验**：`test/rules.test.ts` 的向量与服务端 `CardPatternTest` / `PlayValidatorTest` 一一对应，
  避免客户端在本地拦下服务端认为合法的牌。

## 已知缺口

- `DdzView` 目前不下发「当前最高叫分」，叫分按钮无法在本地置灰（由服务端 `3_200` 裁决）。
- 登录页接受任意 `sessionId`，正式链路（HTTP 登录网关换票）尚未接入。
