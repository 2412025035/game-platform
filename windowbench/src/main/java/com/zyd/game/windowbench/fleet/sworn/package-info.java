/**
 * 结义业务的<b>协议事实</b>与业务原语：命令号、返回码、报文字段名，以及「建队 / 读写 / 商店 / 后门」几条操作路径。
 *
 * <h2>定位</h2>
 * <p>
 * {@link com.zyd.game.windowbench.fleet.sworn.SwornProtocol} 是命令号与返回码的<b>单一来源</b>：
 * 脚本（{@code fleet.script}）、业务原语（{@code SwornTeamOps} / {@code SwornShopOps}）、
 * 替身服务器与用例四处共用。混在脚本类里时，「这条命令号是从哪查来的」要翻一个上千行的文件才找得到。
 * <p>
 * 其余类型：{@link com.zyd.game.windowbench.fleet.sworn.SwornReadPath} 是只读链路，
 * {@link com.zyd.game.windowbench.fleet.sworn.AccountQualifier} 判定账号是否满足业务前提，
 * {@link com.zyd.game.windowbench.fleet.sworn.TeamNameGenerator} 造队名，
 * {@link com.zyd.game.windowbench.fleet.sworn.Backdoor} 走运维后门。
 *
 * <h2>边界：这些命令号是<b>服务端</b>的事实</h2>
 * <p>
 * 取值来自 {@code proto_mapping.xml} 与服务端业务代码（字段名、返回码），所以本包只在
 * 「有对应业务模块的服务端」上才有意义 —— 自有 engine 没有结义业务，本副本保留它是为了压
 * 原版 上游工程 真实服。改命令号前先确认服务端那一侧，别只改这里：错了的表现是「服务器返回未知命令」，
 * 而压测端看起来一切正常。
 * <p>
 * 造队名有一个实测坑：随机生成的短队名会撞上屏蔽词库里的<b>单字符</b>条目（例如 {@code v}、{@code q}），
 * 表现是「创建结义返回包含敏感词」。它和「词库还没加载完」的现象一样，但后者已被实测排除
 * （加载只要几十毫秒）。
 *
 * <h2>并发约定</h2>
 * <p>
 * {@code SwornProtocol} 全是 {@code static final} 常量，无状态、无初始化顺序依赖；
 * 业务原语是无状态工具类，可以跨玩家线程并发调用。需要跨玩家共享的状态一律走
 * {@code FleetMetrics} 或 {@code fleet.cmd.Rendezvous}。
 */
package com.zyd.game.windowbench.fleet.sworn;
