package com.zyd.game.gameserver.module.item.currency;

import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.module.item.JsonlItemCatalog;
import com.zyd.game.misc.item.ItemDefine;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemRef;
import com.zyd.game.misc.item.ItemStorageMode;
import com.zyd.game.misc.item.ItemType;

/**
 * <b>货币这一种物品的「定义来源」</b>：把 {@code currency.jsonl} 的一行翻成 {@link ItemDefine}。
 *
 * <h2>映射规则（只有货币有这几列）</h2>
 * <ul>
 *   <li>{@code 物品上限} → {@code maxAmount}（0 = 不限）；</li>
 *   <li>{@code 上下架} → {@code using}；</li>
 *   <li>{@code 超出上限发邮件} → 溢出策略 {@code MAIL}（没勾时为 {@code CLAMP}）；</li>
 *   <li>{@code 溢出策略} / {@code 折算目标} / {@code 折算比例} → 溢出规则
 *       （2026-12-11 新增的三列，解析见 {@link #overflowOf}）；</li>
 *   <li>存储形态固定 {@code LEDGER}（见下面「为什么货币必须是 ledger」）。</li>
 * </ul>
 *
 * <h2>为什么货币必须是 {@code LEDGER}（2026-12-11 裁决 A5）</h2>
 * 货币、积分是「要能追扣到负数、要能回答『这条命令当时改了什么、为什么』」的那一类 ——
 * {@link ItemStorageMode#LEDGER} 的注释里写的就是它们。表里没有「存储形态」列，所以这个结论
 * 落在类型包：货币是流水物品，材料不是（材料只有单格堆叠上限、没有持有上限，也没有审计需求）。
 *
 * <p><b>它同时是 {@code user_item_ledger} 在运行期唯一的写入来源</b>：所有定义都声明 {@code ROW}
 * 时，{@code EngineRuntimeExtension} 装配的流水日志与刷库步骤虽然存在，却一行也写不出来
 * （2026-12-11 核对发现的问题）。货币声明成 {@code LEDGER} 之后，货币的每次变更都会追加一行，
 * 流水不再只由用例写入。
 *
 * <p><b>代价</b>：{@code LEDGER} 物品要求审计流水与命令记录都在位（{@code requireAuditStore} /
 * {@code requireCommandStore}）—— 生产装配两者都有；只有用例 / 演算才会缺，而它们用的是
 * 自己的定义目录，不受这里影响。
 *
 * <p><b>三列与「超出上限发邮件」的关系</b>：{@code 溢出策略} 是权威列；留空时才回落到
 * {@code 超出上限发邮件}（勾了为 {@code mail}、没勾为 {@code clamp}）。两者都表达时以新列为准 ——
 * 旧列只是历史产物里的开关，不能反过来覆盖策划显式写的策略。{@code convert} 的目标与比例
 * 跟着策略走：策略不是 {@code convert} 却填了目标或比例，会在 {@link ItemOverflowRule}
 * 构造期报错，而不是被静默忽略（「配了却按截断走」是最难查的一类问题）。
 *
 * <p><b>为什么「超出上限发邮件」只在有上限时才算 MAIL</b>：不限上限的定义永远不会溢出，
 * 配成 {@code MAIL} 会撞上 {@link ItemDefine} 构造期那条「不限就别配策略」。那几行数据
 * （{@code limit = 0} 却勾了发邮件）是表里的笔误，这里按 {@code CLAMP} 兜住 ——
 * 不因为一行笔误让整份配置起不来，也不把它升级成启动期错误（真实产物里就有这样的行，
 * 报出来会拦住整份配置装载）。
 *
 * <p><b>为什么映射写在这里，而不是在 {@code JsonlItemCatalog} 里按类型分支</b>：
 * 「货币的上限怎么算」是货币自己的知识。加一种物品（例如材料、碎片）时，
 * 只在它自己的类型包里写一份 {@code Source}，跨类型的 {@code JsonlItemCatalog} 只加一行引用 ——
 * 否则每加一种物品都要回到公共类里加一个 {@code if}。
 *
 * <p><b>并发</b>：无状态（只持一个不可变实例），可共享。
 */
public final class CurrencyItemSource {

    /** 无状态，共享一个实例（供 {@link JsonlItemCatalog#SOURCES} 引用）。 */
    public static final JsonlItemCatalog.Source INSTANCE = new JsonlItemCatalog.Source(
            ItemType.CURRENCY, ItemConfigTables.CURRENCY, CurrencyCatalog::get,
            row -> ((CurrencyConfig) row).id(),
            row -> {
                CurrencyConfig config = (CurrencyConfig) row;
                return new ItemDefine(ItemType.CURRENCY, (int) config.id(), config.limit(),
                        config.using(), ItemStorageMode.LEDGER, overflowOf(config));
            });

    /**
     * 溢出规则：{@code 溢出策略} 优先，留空时按 {@code 超出上限发邮件} 推断。
     *
     * <p>没有上限时 {@code sendMail} 无从触发，按 {@code CLAMP}（见类注释）；
     * 显式配了非 {@code clamp} 策略却又没有上限，属于配置错误，交给 {@link ItemDefine}
     * 构造期报错 —— 启动期由 {@code ItemConfigTables} 转成带行号的配置问题。
     *
     * @param config 货币行
     * @return 溢出规则
     * @throws IllegalArgumentException 策略原文不认识、{@code convert} 缺目标 / 比例，
     *                                  或目标写法不是 {@code <type>.<id>}
     */
    public static ItemOverflowRule overflowOf(CurrencyConfig config) {
        if (!config.hasOverflowPolicy()) {
            return config.limit() > 0 && config.sendMail()
                    ? ItemOverflowRule.MAIL
                    : ItemOverflowRule.CLAMP;
        }
        ItemOverflowPolicy policy = ItemOverflowPolicy.of(config.overflowPolicy());
        if (policy != ItemOverflowPolicy.CONVERT) {
            return ItemOverflowRule.of(policy);
        }
        return new ItemOverflowRule(policy, targetOf(config.overflowTarget()), config.overflowRatio());
    }

    /**
     * 解析折算目标（{@code <type>.<id>}，例如 {@code currency.1101001}）。
     *
     * <p>写法与 {@link ItemRef#summary()} 一致，是为了让「报错里的写法」与「配置里该写的写法」
     * 是同一个字符串 —— 否则排错时要在两种格式之间翻译一次。
     */
    private static ItemRef targetOf(String text) {
        String value = text == null ? "" : text.trim();
        int dot = value.indexOf('.');
        if (dot <= 0 || dot == value.length() - 1) {
            throw new IllegalArgumentException("溢出策略是 convert 时折算目标必须写成 <type>.<id>"
                    + "（例如 currency.1101001），实际是「" + value + "」");
        }
        ItemType type = ItemType.ofStorageName(value.substring(0, dot));
        long id;
        try {
            id = Long.parseLong(value.substring(dot + 1));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("折算目标的 id 不是整数：「" + value + "」", e);
        }
        return new ItemRef(type, (int) id);
    }

    private CurrencyItemSource() {
    }
}
