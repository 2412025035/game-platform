package com.zyd.game.gameserver.db.runtime;

import com.zyd.game.gameserver.db.config.ConnPoolSpec;

/**
 * <b>建池接缝</b>：把一份 {@link ConnPoolSpec} 变成物理连接池。
 *
 * <p><b>为什么要有这个接口</b>：{@link DbManager} 的「懒建池」逻辑（首次取库才建、同一份池参数
 * 只建一个、销毁后不再建）全是纯逻辑，不需要真库。生产实现走
 * {@code HikariPools.create(...)}；用例注入一个记账的假实现，就能断言
 * 「init 不建池 / 同实例共享 / 并发只建一次 / destroy 关全部」而完全不连库。
 *
 * <p><b>调用约定</b>：{@link DbManager} 只在生命周期锁内调用它，因此实现<b>不必</b>线程安全，
 * 也不会被同一个 {@link ConnPoolSpec} 并发调用两次。
 */
@FunctionalInterface
interface PoolFactory {

    /**
     * 建一个池。
     *
     * @param spec          建池参数（URL / 账号 / 口令 / 驱动 / 属性）
     * @param poolNameHint  池名提示（排障用；实现可以忽略）
     * @return 已建好的池，不能为 {@code null}
     */
    PoolEntry create(ConnPoolSpec spec, String poolNameHint);
}
