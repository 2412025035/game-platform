package com.zyd.game.gameserver.writebehind;

import com.zyd.game.gameserver.module.activity.config.ActivityConfigCaches;
import com.zyd.game.gameserver.module.activity.config.GameParamCache;
import com.zyd.game.gameserver.module.activity.config.GameParams;
import com.zyd.game.misc.writebehind.FlushParamSource;

/**
 * <b>把运营参数缓存接成刷库抽象的取值来源</b>：{@code GameParams} → {@link FlushParamSource}。
 *
 * <p><b>为什么参数未启用时返回空而不是报错</b>：刷库抽象的取值口径就是「取不到 → 用默认值」，
 * 而「没配参数库」正是取不到的一种。报错会让没配参数库的部署连物品刷库都起不来。
 *
 * <p><b>为什么每次调用都读一遍快照</b>：调度节拍是 200ms，读的是 {@code volatile} 字段里的
 * 不可变对象（一次 Map 查），代价可忽略；缓存住反而会让「改了参数、多久生效」多一个答案。
 *
 * <p><b>并发</b>：无状态（{@code ActivityConfigCaches} 的快照本身是 {@code volatile} 不可变对象）。
 */
public final class GameParamsFlushSource implements FlushParamSource {

    @Override
    public java.util.Optional<String> text(String table, String key) {
        GameParams snapshot = ActivityConfigCaches.paramsOrEmpty()
                .map(GameParamCache::snapshot)
                .orElse(GameParams.empty());
        return snapshot.text(table, key);
    }
}
