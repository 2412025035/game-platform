package com.zyd.game.gameserver.module.item;

import com.zyd.game.gameserver.module.item.currency.CurrencyItemSource;
import com.zyd.game.gameserver.module.item.stuff.StuffItemSource;
import com.zyd.game.misc.item.ItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemType;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.ToLongFunction;

/**
 * <b>用 JSONL 配置回答「物品定义」</b>：把各物品类型包（{@code currency} / {@code stuff}）的 Catalog
 * 接成 {@link ItemCatalog}，供 {@code UserItemService} 这类调用方按「类型 + id」查上限与启停。
 *
 * <h2>它为什么在物品模块根包，而不在某个类型包里</h2>
 * 本类是<b>跨类型的装配层</b>：它要知道「哪张表提供哪种 {@link ItemType}」，这是类型之间的关系，
 * 不属于任何单一类型。每种物品自己的定义、读取契约与 Catalog 放在各自的包
 * （{@code module.item.currency} / {@code module.item.stuff}），加一种物品只加一个类型包 + 一行来源。
 *
 * <h2>只映射已经确认的语义</h2>
 * <ul>
 *   <li>{@link ItemType#CURRENCY} ← {@code currency.jsonl}：{@code 物品上限} → {@code maxAmount}
 *       （0 = 不限），{@code 上下架} → {@code using}（映射写在 {@code CurrencyItemSource} 里）；</li>
 *   <li>{@link ItemType#PROP} ← {@code stuff.jsonl}：{@code maxAmount} 固定 0（不限）——
 *       材料表<b>没有</b>「持有上限」这一列，只有「单格堆叠上限」，而两者不是一回事：
 *       堆叠是背包的格子怎么装，持有上限是「一个人最多能有多少」。没有这一列就按「不限」，
 *       不能拿堆叠上限取代（那会让 9999 个堆叠上限变成「最多持有 9999」，语义完全不同）。</li>
 * </ul>
 *
 * <h2>为什么 {@code PROP} 只查 {@code stuff}</h2>
 * {@link ItemType} 把碎片、材料都合并成 {@code PROP}（存储与增减语义相同）。
 * 目前只有材料迁进了 JSONL，所以 {@link #SOURCES} 里只有 {@code stuff} 指向 {@code PROP}；
 * <b>迁入 prop / piece 之后，加一个类型包并往 {@link #SOURCES} 加一行即可</b>（同一类型可以有多张表，
 * {@link #define} 按列表顺序取第一个命中的，所以 id 段必须不重叠 —— 这条由
 * {@link ItemIdOverlapRule} 在启动期校验）。
 *
 * <h2>前置条件：配置必须已装载</h2>
 * 本类不持有数据，每次查都委托各类型的 Catalog。那些 Catalog 在没装载时<b>抛</b>（装配错误），
 * 所以本类必须只在 {@link com.zyd.game.gameserver.config.tables.ConfigTablesInitial} 跑过之后使用 ——
 * 组合根构造 {@code UserItemService} 时传它即可：
 * <pre>{@code new UserItemService(JsonlItemCatalog.INSTANCE, store)}</pre>
 *
 * <p><b>并发</b>：无状态（委托的 Catalog 都是只读快照），可并发调用。
 */
public final class JsonlItemCatalog implements ItemCatalog {

    /** 无状态，共享一个实例。 */
    public static final JsonlItemCatalog INSTANCE = new JsonlItemCatalog();

    /**
     * <b>一张表提供的物品定义来源</b>：类型 + 「按 id 从已装载的表取一行」+ 「把行翻成定义」。
     *
     * <p><b>为什么要有这个列表</b>：加一张表时最容易漏的是「表进了 {@link ItemConfigTables}，
     * 但没接进 {@code ItemCatalog}」—— 表现是那批物品全部 {@code DEFINE_NOT_EXIST}（发不出去），
     * 而不是报错。这里把「哪张表提供哪种定义」写成唯一一份数据：查定义（{@link #define}）与
     * 跨表校验（{@link ItemIdOverlapRule}）都读它，漏接会被启动期校验当场指出。
     *
     * <p><b>为什么是公开类型</b>：各物品类型包（例如 {@code currency} / {@code stuff}）各自提供一个
     * {@code Source} 实例，它们与本类不在同一个包。把「上限与启停怎么映射」写在类型包自己的
     * {@code XxxItemSource} 里，而不是在这里按类型分支 —— 加一种物品时，本类只加一行引用。
     *
     * @param type      这张表提供哪种物品类型
     * @param tableName 产物名（与 {@code Sheet/@table} 一致）
     * @param rowOf     按 id 从<b>已装载</b>的表取一行；没有返回 {@code null}
     * @param idOf      从行里取定义 id（用于跨表重叠检查）
     * @param defineOf  把行翻成 {@link ItemDefine}（上限与启停的映射规则写在各自的类型包里）
     */
    public record Source(ItemType type, String tableName, LongFunction<Object> rowOf,
                         ToLongFunction<Object> idOf, Function<Object, ItemDefine> defineOf) {
    }

    /**
     * 当前提供物品定义的表。
     *
     * <p><b>加一种物品的做法</b>：建一个类型包（定义 + 读取契约 + Catalog + {@code Source}），
     * 在 {@link ItemConfigTables} 加装载步骤，再在这里加一行 {@code Source} ——
     * 两处都要改，而漏改第二处的后果由 {@link ItemIdOverlapRule} 与「定义可解析」校验保证。
     * 同一个 {@link ItemType} 可以有多张表（例如 {@code prop} 与 {@code limited_time_prop}），
     * 那时<b>id 段必须不重叠</b>：{@link #define} 按列表顺序取第一个命中的。
     */
    static final List<Source> SOURCES = List.of(
            CurrencyItemSource.INSTANCE,
            StuffItemSource.INSTANCE);

    private JsonlItemCatalog() {
    }

    /**
     * 按「类型 + 定义 id」查定义。
     *
     * @return 定义；<b>id 不存在</b>返回空（这是正常的业务结论，调用方要把它变成
     *         {@code DEFINE_NOT_EXIST} 回给发起方）
     * @throws IllegalStateException    配置还没装载（装配错误，不是「查不到」）
     * @throws IllegalArgumentException 类型为空 / 不认识的类型
     */
    @Override
    public Optional<ItemDefine> define(ItemType type, int defineId) {
        if (type == null) {
            throw new IllegalArgumentException("物品类型不能为空");
        }
        if (defineId <= 0) {
            // ItemDefine 自身要求 id > 0，所以「非正数」不可能有定义。返回空而不是抛：
            // 调用方把 id 原样回成 DEFINE_NOT_EXIST 即可，不该因为一个坏请求让整批失败。
            return Optional.empty();
        }
        boolean knownType = false;
        for (Source source : SOURCES) {
            if (source.type() != type) {
                continue;
            }
            knownType = true;
            Object row = source.rowOf().apply(defineId);
            if (row == null) {
                continue;
            }
            if (source.idOf().applyAsLong(row) != defineId) {
                // 库里的 id 超出 int 范围时会在这里暴露：静默截断会让两行定义共用同一个 ItemDefine。
                throw new IllegalStateException("定义 id 超出 int 范围：" + source.tableName()
                        + " 里的 " + source.idOf().applyAsLong(row) + "（物品 id 是 int）");
            }
            return Optional.of(source.defineOf().apply(row));
        }
        if (!knownType) {
            throw new IllegalArgumentException("不认识的物品类型：" + type);
        }
        return Optional.empty();
    }
}
