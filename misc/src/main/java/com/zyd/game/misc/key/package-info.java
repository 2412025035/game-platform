/**
 * <b>key 的构造与前缀</b>：Redis 计数器/缓存键的拼装规则与命名空间常量。
 *
 * <p><b>为什么在 {@code misc} 而不是某个服的业务包</b>：这些键是<b>跨角色共享的线上契约</b> ——
 * 游戏服写、GM/统计读，或者反过来。放在某一个服的包里，另一个角色要么复制一份（必然漂移），
 * 要么反向依赖那个服（依赖方向就坏了）。放在公共层，谁都能用、且只有一份定义。
 *
 * <p><b>零第三方依赖</b>：本包只用 {@code java.base}（{@code String}/{@code StringBuilder}），
 * 所以 {@code misc} 模块"没有 {@code requires}"这条约束仍然成立。
 *
 * <p><b>三个类各管一件事</b>：
 * <ul>
 *   <li>{@link com.zyd.game.misc.key.KeyBuilder}：<b>怎么拼</b>（前缀 + 分隔符 + 参数）；</li>
 *   <li>{@link com.zyd.game.misc.key.RedisNames}：Redis 逻辑库名（key 的第一段）；</li>
 *   <li>{@link com.zyd.game.misc.key.CounterKeys}：计数器前缀（key 的第一段，数值型）。</li>
 * </ul>
 *
 * <p><b>改这些值的后果</b>：前缀或分隔符错一个字符，读写就落在两个不同的键上 ——
 * 计数看起来「归零」、排行看起来「清空」，而两条日志都不报错。所以它们都有
 * {@code BorrowedConstantParityTest}（在 {@code mainserver} 的测试树里）用反射逐项比对
 * 「自有实现 vs 借来实现」，直到借来的构件彻底退出。
 *
 * <p><b>失效条件</b>：借来的 {@code pjc5-misc} 从依赖树移除后，那条比对用例会因为
 * {@code Class.forName} 失败而红 —— 届时把用例一起删掉即可（它存在的唯一目的就是证明"抄对了"）。
 */
package com.zyd.game.misc.key;
