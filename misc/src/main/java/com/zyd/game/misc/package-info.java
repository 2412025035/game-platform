/**
 * 公共领域层（Misc）：<b>游戏服 / 跨服 / GM 三个角色共用的纯领域模型</b>。
 *
 * <p><b>定位</b>：本模块只放「三个角色都要用、且不依赖任何运行时基础设施」的东西 ——
 * 目前是区服目录（{@link com.zyd.game.misc.zone}）与战区规则/快照/查询发布契约
 * （{@link com.zyd.game.misc.warzone}）。它不是引擎、不是存储、也不是通信层。
 *
 * <p><b>为什么单独一个模块而不是写入 mainserver</b>：mainserver 是「游戏服基础架构层」，
 * 它依赖外部的引擎与 userjob；跨服与 GM 不需要那些东西。若把战区模型放进 mainserver，
 * 跨服与 GM 就必须继承整套外部依赖 —— 而任务书 §8.2 的验收恰恰是
 * 「查询测试样例的 classpath 不含 mainserver、旧引擎仍能运行」。
 *
 * <p><b>依赖方向</b>（必须保持单向）：
 * <pre>
 * 游戏服组合根 ─┐
 * 跨服组合根 ──┼──→ misc（区服目录 / 战区规则 / 版本快照 / 查询与发布契约）
 * GM 查询/管理 ┘       │
 *                      └──→ JDK
 * </pre>
 * 反方向的任何依赖（misc → mainserver / engine / DB / Redis）都是设计退化：
 * 它会让「只想查一次战区」的进程被迫拉起整套服务。
 *
 * <p><b>并发</b>：本模块的类型以不可变值对象为主（{@code record} + 防御性拷贝）。
 * 唯一的可变状态是发布侧仓储，而它是<b>契约</b>（{@code WarZoneRepository}），
 * 实现方负责并发语义，本模块不提供静态单例。
 */
package com.zyd.game.misc;
