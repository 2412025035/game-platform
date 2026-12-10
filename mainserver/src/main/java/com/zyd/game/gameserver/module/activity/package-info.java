/**
 * <b>活动模块</b>：活动相关的玩法配置、运营参数与客户端配置握手。
 *
 * <h2>本包负责什么</h2>
 * <ul>
 *   <li>{@code ConfigHandshakeListeners}：客户端配置握手（cmd {@code 90_1_0}）——
 *       客户端上报本地各族版本，服务端只下发不一致的族。它读的是
 *       {@code module.activity.config.ActivityConfigCaches} 里的玩法配置版本；</li>
 *   <li>活动配置本身（库连接、缓存、快照）在子包 {@code config} 里。</li>
 * </ul>
 *
 * <h2>为什么握手在这里</h2>
 * 握手比对的是<b>玩法配置的族与版本</b>，是活动/玩法数据的下发协议，不是游戏服基础配置的加载。
 * 它依赖玩法配置缓存，所以跟着玩法配置一起放在活动模块 ——
 * 放回 {@code config} 会让公共配置包认识玩法配置。
 *
 * <h2>边界</h2>
 * 本模块<b>不</b>持有用户、会话或战斗状态；不建自己的线程池（握手在会话 lane 上执行）。
 * 未来具体的活动玩法（签到、抽奖、活动商店）应作为本模块下的子包加入，而不是塞进 {@code config}。
 */
package com.zyd.game.gameserver.module.activity;
