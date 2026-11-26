package com.zyd.game.misc.item;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * {@link ItemCatalog} 的内存实现：给用例与「静态定义」场景用。
 *
 * <p><b>不是生产默认实现</b>：生产定义来自配置（见 {@link ItemCatalogFile}），由组合根装配。
 * 这里存在是为了让**写侧的校验逻辑**能在<b>不起库、不起引擎</b>的情况下被钉住 ——
 * 那正是「校验写错但没人发现」最容易发生的地方。
 * 写侧在 {@code com.zyd.game.gameserver.user.item}，本类只提供定义。
 *
 * <p><b>并发</b>：构造后不可变，可跨线程共享。
 */
public final class SimpleItemCatalog implements ItemCatalog {

    private final Map<Key, ItemDefine> defines;

    public SimpleItemCatalog(Iterable<ItemDefine> defines) {
        Map<Key, ItemDefine> map = new HashMap<>();
        for (ItemDefine define : defines) {
            Key key = new Key(define.type(), define.id());
            if (map.put(key, define) != null) {
                throw new IllegalArgumentException("物品定义重复（同一类型同一 id）："
                        + define.type().storageName() + ":" + define.id());
            }
        }
        this.defines = Map.copyOf(map);
    }

    public static SimpleItemCatalog of(ItemDefine... defines) {
        return new SimpleItemCatalog(java.util.List.of(defines));
    }

    @Override
    public Optional<ItemDefine> define(ItemType type, int defineId) {
        if (type == null) {
            return Optional.empty();
        }
        return Optional.ofNullable(defines.get(new Key(type, defineId)));
    }

    /** 定义条数（诊断用）。 */
    public int size() {
        return defines.size();
    }

    private record Key(ItemType type, int id) {
    }
}
