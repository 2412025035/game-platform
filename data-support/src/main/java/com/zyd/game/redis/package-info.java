/**
 * Redis 客户端层（公共基础设施）：<b>按用途建池、按名取节点、只暴露用到的命令</b>。
 *
 * <p><b>定位</b>：与 {@code jdbc-support} / {@code jdbc-pool} 同一层。谁都可以依赖它，
 * 它不依赖任何角色。它<b>不认识配置来源</b>（资源库 / XML / 命令行）—— 调用方把
 * {@link com.zyd.game.redis.RedisNodeSpec} 传进来，本模块负责建池与命令。
 *
 * <p><b>依赖方向</b>：只依赖 Jedis 与 slf4j-api。日志实现由消费方绑定
 * （mainserver 用 log4j-slf4j2-impl）。
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>命令集合只有六条</b>（{@code get/set/del/incr/expire/mset}）：现有代码只用到这些。
 *       要加就在 {@link com.zyd.game.redis.RedisNode} 上加，<b>不要</b>在调用点自己借连接
 *       —— 那会让连接泄漏与超时口径各写一份；</li>
 *   <li>{@link com.zyd.game.redis.RedisLock} 是<b>跨进程</b>锁，与包内的 {@code ReentrantLock}
 *       不是一回事：它防的是多进程同时做同一件事，不防同进程内的重入；</li>
 *   <li>Redis 不可达时的行为要在使用点明确：本仓库的约定是「启动期失败」而不是降级
 *       （半可用会变成「服务在跑、但登录全失败」）。</li>
 * </ul>
 */
package com.zyd.game.redis;
