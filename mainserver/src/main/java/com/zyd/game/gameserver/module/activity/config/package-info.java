/**
 * <b>活动模块 · 配置</b>：玩法配置（按版本下发给客户端）与运营参数（运维随时改的键）。
 *
 * <h2>本包负责什么</h2>
 * <ul>
 *   <li>{@code GameplayConfigDb} / {@code GameplayConfigCache}：玩法配置库连接与「每族当前版本」缓存；</li>
 *   <li>{@code GameParamDb} / {@code GameParamCache} / {@code GameParams}：运营参数库连接与不可变快照；</li>
 *   <li>{@code ActivityConfigCaches}：上面两类缓存的组合根（独立建连接、独立刷新、独立报状态）；</li>
 *   <li>{@code ActivityConfigInitial}：配置链里的一步，排在真配置之后。</li>
 * </ul>
 *
 * <h2>为什么这些配置在活动模块，而不在 {@code config}</h2>
 * {@code config} 只放<b>真·游戏服配置</b>（启动期的有序初始化链、资源库连接、{@code CommonConfig} /
 * {@code PackageStateConfig}）与通用的 JSONL 读取机制。玩法配置与运营参数是<b>玩法/活动数据</b>：
 * 玩法配置按版本下发给客户端，运营参数是活动开关与上限这类随时会改的值 ——
 * 它们的使用者与失效判据都属于活动域，所以直接放在这里，而不是让公共配置包认识玩法。
 *
 * <h2>启用语义</h2>
 * 两个库配置<b>默认都不启用</b>（不设各自的 {@code -D} 就是「本进程没有这类配置」），
 * 与仓库「加密能力默认关闭」同一条：升级一次部署不该因为少配一个键就起不来。
 * <b>配了就必须生效</b>：文件读不了、缺键、键名写错，一律启动期抛并指名是哪个文件哪个键 ——
 * 静默退回「不启用」会让运维以为配置在热更、实际从来没读过。
 *
 * <h2>与真配置的协作</h2>
 * 「一起刷」「一起算指纹」由组合根（{@code AdminHandler_ReloadConfig} /
 * {@code EngineRuntimeExtension}）把两边拼起来；本包不反向依赖 {@code config} 的缓存持有者，
 * 只依赖它的纯函数工具（{@code ConfigFingerprint}）与通用装载机制。
 */
package com.zyd.game.gameserver.module.activity.config;
