# Actor 规则：历史接入案例、已删除的维度概念与压力通道实测（2026-09-24 ～ 2026-12-29）

> **归档说明（2026-12-29）**：从 `actor-virtual/src/main/java/com/zyd/game/actor/actor-key-rules.md` 迁出的历史段落（原文、原缩进，保留当时的条目标题）。只读历史，不作现行口径；现行规则见原文件 §1–§6。

## 1. 历史接入案例（原 §1.2 子条）

    - 历史接入案例（原业务实现已不在本仓库，仅作模式参考）：
        - 曾以 `UserSwornTeamActor`（内部属性 = 该玩家的待落库结义积分增量）
            + `SwornUserActorModule`（类型入口，`StatefulActorTypeEntry<UserSwornTeamActor>`）
            + `SwornTeamActorModule`（`StatefulActorTypeEntry<SwornTeamActor>`，队伍实体）接入
        - 该案例展示：`onCreate` 初始化、消息改内部属性、`onPassivate` 批量落库失败则
          `RETRY_LATER`（只抵扣本次已落库量）、`onDestroy` 收尾；并明确标注落库是
          **at-least-once**（累加型写操作重试可能重复累加）
        - 可运行的参照见本模块测试 `ActorTypeContractTest` / `ActorPassivationSemanticsTest`

## 2. 待定事项：已整体删除的维度枚举 / 按维度注册 / 主体在线表（2026-09-24）

    - **待定事项（2026-09-24）**：曾经有"维度枚举 + 按维度注册规则 + 主体在线表"
      （`ActorScope` / `ActorLifecycleRules` / `ActorSubjectAlive`），已整体删除 ——
      它们服务的是"跨模块复用同一维度规则"这个**还没有使用者**的能力，代价是 6 个概念 +
      2 个进程级静态状态。恢复方式（"如何判断主体是否在线"定了之后）见
      `archive/module-docs/actor-virtual/actor-stateful-design.md` §25.7；挂载点就是本方法，**不需要改邮箱**

## 3. 压力通道的实测口径与决策（2026-09-24）

    - **压力通道的实测口径与决策**（2026-09-24，实测台 `ActorRecyclePressureBench`，
      数据在 `platform-results/2026-09-24_182022-recycle-pressure/`，分析见 `archive/module-docs/actor-virtual/actor-stateful-design.md` §25.11）：
        - 它表达的是"系统忙"，与"某些 actor 空闲"只是**弱相关**：
          候选都忙时 `pressure=2 / scanned=1479 / recycled=0`（生产参数、12 核、窗口 64、中位数 of 3）；
          混合负载（56 忙 + 8 空闲候选）下它把回收从 30038ms 提前到 10045ms
        - **收益上界 = `min(压力冷却, 扫描节拍) − 空闲门槛`**：它不能越过空闲门槛，
          也不能加速一轮全量扫描，只能让扫描更早开始
        - **调冷却/阈值只影响代价，不影响收益**（冷却 10s→1s：`pressure` 2→10，`recycled` 仍为 0）
        - **决策（2026-09-24）：保持现状**。理由：生产默认 `lifecycle="ALWAYS_ALIVE"` 时
          `recyclableMailboxCount == 0` 空转短路，代价与收益都是 0；启用 per-actor 空闲回收后
          代价在吞吐上测不出（<1.5% 散布），收益则如上式所限。
          **重新评估的触发条件**：业务真的启用 per-actor 空闲回收，且在意"空闲后多久被收" ——
          那时先调小 `mailboxRecyclerCheckMs`（收益与负载形状无关），再考虑换判据
          （方向是"回收候选占比 / 邮箱数上限"，不是加大冷却）
