package com.zyd.game.gameserver.id;

import java.util.concurrent.atomic.AtomicReference;

import com.zyd.game.gameserver.db.DbNames;
import com.zyd.game.gameserver.db.runtime.DbManager;

/**
 * <b>玩家 id 的唯一发号入口</b>：{@code originZoneId * 10_000_000 + seq}（见 {@code ZoneUserIdCodec}）。
 *
 * <h2>为什么要有这个持有者</h2>
 * {@link ZoneUserSeqGenerator} 需要一条到 {@code zone_user_seq} 的连接，而那个类本身不依赖任何单例。
 * 登录路径（{@code UserLoginParam4Test}）需要「拿一个能用的发号器」，但<b>不能在类初始化时</b>
 * 去取 {@link DbManager} —— 那会把「连库时点」提前到第一次触碰本类的时候，与引擎的启动顺序脱钩。
 * 所以这里做<b>懒初始化</b>：第一次真正发号时才向 {@link DbManager} 要执行器。
 *
 * <h2>为什么号段表在 {@code resource} 库</h2>
 * 发号在登录热路径上。多一个「必须单独配置的连接」就多一个能让登录直接失败的原因；
 * 而 {@code resource} 在启动链最前面就已登记（{@code LogicDbSource} 的 {@code resource} 别名），
 * 发号又是低频写（每 {@code step} 个号一次 UPDATE）。见 {@code db/schema/05-resource.schema.sql}。
 *
 * <h2>并发</h2>
 * {@link AtomicReference} + CAS：多个登录线程同时首次发号时，只有一个真正创建生成器，
 * 其余用它的结果。生成器本身线程安全（号段在内存里按 CAS 抢）。
 */
public final class ZoneUserIdAllocator {

    /** 默认批号步长：一次抢 1000 个号，进程内用完再抢。 */
    static final int DEFAULT_STEP = 1000;

    private static final AtomicReference<ZoneUserSeqGenerator> INSTANCE =
            new AtomicReference<ZoneUserSeqGenerator>();

    private ZoneUserIdAllocator() {
    }

    /**
     * 发一个属于该原始区号的玩家 id。
     *
     * @param originZoneId 原始区号（玩家注册的区服，合服后不变）
     * @throws IllegalStateException 号段表所在库不可用（{@code resource} 未登记 / 连接失败）
     * @throws IllegalArgumentException 区号越界（见 {@code ZoneUserIdCodec#encode}）
     */
    public static long nextUserId(int originZoneId) {
        return generator().nextUserId(originZoneId);
    }

    /** 当前生成器（懒建）；只给同包用例与诊断用。 */
    static ZoneUserSeqGenerator generator() {
        ZoneUserSeqGenerator current = INSTANCE.get();
        if (current != null) {
            return current;
        }
        ZoneUserSeqGenerator created = new ZoneUserSeqGenerator(
                DbManager.getInstance().asSqlExecutor(DbNames.RESOURCE), DEFAULT_STEP);
        if (INSTANCE.compareAndSet(null, created)) {
            return created;
        }
        return INSTANCE.get();
    }

    /** 丢弃缓存的生成器（只给用例用：切换库 / 重置号段后必须重新拿）。 */
    static void resetForTest() {
        INSTANCE.set(null);
    }
}
