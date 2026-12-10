/**
 * 游戏服的 Redis <b>装配层</b>：读资源库配置（{@code RedisConfigLoader}）+ 启动/关闭接线（{@code RedisProvider}）。
 *
 * <p><b>定位</b>：Redis 客户端本体（节点表 / 连接池 / 六条命令 / 跨进程锁）已于 2026-11-19 抽到
 * 公共层 {@code com.zyd.game:data-support}（包 {@code com.zyd.game.redis}），别的角色也能用。
 * 本包只留两件「游戏服特有」的事：
 * <ul>
 *   <li>{@code RedisConfigLoader}：资源库的哪张表、哪个作用域、多地址/主从读怎么拒绝 ——
 *       这些是<b>部署数据</b>的形状，不是 Redis 的能力；</li>
 *   <li>{@code RedisProvider}：{@code ConfigInitial} 的启动/关闭接线，把节点表交给
 *       {@code RedisManager}，并按区服资源把「用途 → 节点」暴露给领域代码。</li>
 * </ul>
 *
 * <p><b>必须知道的边界</b>：
 * <ul>
 *   <li><b>6 个逻辑节点名是契约</b>：{@code cache / counter / rank / session / map / battle}
 *       （常量在 {@code misc} 的 {@code RedisNames}）。名字错的表现是「连接到了别的实例」，
 *       而不是连不上 —— 数据看起来在、但不在你以为的地方；</li>
 *   <li>跨进程锁是 {@code com.zyd.game.redis.RedisLock}，与本包无关；它防多进程，不防同进程重入；</li>
 *   <li>Redis 不可达时的行为要在使用点明确：本仓库的约定是「启动期失败」而不是降级
 *       （半可用会变成「服务在跑、但登录全失败」）。</li>
 * </ul>
 */
package com.zyd.game.gameserver.redis;
