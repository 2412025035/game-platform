package com.zyd.game.gameserver.module.item;

import com.zyd.game.config.gen.Tables;
import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.gameserver.config.tables.ConfigTableProvider;
import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyConfig;
import com.zyd.game.gameserver.module.item.currency.CurrencyItemSource;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.gameserver.module.item.stuff.StuffConfig;
import com.zyd.game.config.runtime.LoadedTable;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import com.zyd.game.misc.item.ItemOverflowRule;
import com.zyd.game.misc.item.ItemType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * <b>物品模块向通用装载器登记内容表</b>：currency（货币）与 stuff（材料）。
 *
 * <h2>校验什么</h2>
 * 类型与范围已经由导出侧 schema 拦过一遍；这里只保留<b>生成代码与 schema 表达不了、
 * 但服务端必须立刻知道</b>的规则：
 * <ul>
 *   <li>id 是正整数 —— 0 与负数会和「查不到」撞车，业务会把它们当成新定义处理；</li>
 *   <li>名字非空 —— GM 列表与日志靠它认人；</li>
 *   <li>标记位只认 0/1 —— 生成代码把它读成 int，2 会被当成 true，而 Excel 里填 2 通常是笔误；</li>
 *   <li>子类只认 1/2/3、两个上限非负 —— 代码按它们分支与比较；</li>
 *   <li>同一物品类型下多张来源表的 id 不重叠（{@link ItemIdOverlapRule}）；</li>
 *   <li>溢出三列能组合成一条规则，且 {@code convert} 的目标确实存在（2026-12-11 新增列）。</li>
 * </ul>
 *
 * <p><b>为什么溢出三列的校验要在这里，而不是等 {@code CurrencyItemSource} 构造时</b>：
 * 构造发生在 {@code install}，那时配置已经被当作可用；错误要么变成启动崩溃、要么被吞成
 * 「这一行没装上」。校验期逐行报出「哪一行、哪一列、写了什么」才是可修的错误。
 * 展示字段（品质 / 资源路径 / 描述等）不校验：服务端不读它们，且它们在服务端产物里已经被裁掉。
 *
 * <h2>安装是「先清后装」</h2>
 * 热更会重复调用 {@link #install}，而 Catalog 只允许装一次。先 {@link #clear()} 再装，
 * 保证每次都是「整份换掉」而不是「两份混着用」。清空发生在校验全部通过之后，
 * 所以校验失败时旧快照还在。
 *
 * <p><b>并发</b>：只在启动链与热更入口（单线程）调用。
 */
public final class ItemConfigTables implements ConfigTableProvider {

    /** 无状态，共享一个实例。 */
    public static final ItemConfigTables INSTANCE = new ItemConfigTables();

    /** 产物清单里的货币表逻辑名（与 Luban 产物文件名反推的 table 一致）。 */
    public static final String CURRENCY = "currency";
    /** 产物清单里的材料表逻辑名。 */
    public static final String STUFF = "stuff";

    private ItemConfigTables() {
    }

    @Override
    public List<String> requiredTables() {
        return List.of(CURRENCY, STUFF);
    }

    @Override
    public List<ConfigProblem> validate(Tables tables) {
        List<ConfigProblem> problems = new ArrayList<>();
        List<Long> currencyIds = new ArrayList<>();
        List<CurrencyConfig> currencyConfigs = new ArrayList<>();
        List<com.zyd.game.config.gen.item.Currency> currencyRows = tables.getTbCurrency().getDataList();
        for (int i = 0; i < currencyRows.size(); i++) {
            com.zyd.game.config.gen.item.Currency row = currencyRows.get(i);
            int line = i + 1;
            currencyIds.add(row.id);
            CurrencyConfig config = CurrencyConfig.from(row);
            currencyConfigs.add(config);
            if (row.id <= 0) {
                problems.add(rowProblem(CURRENCY, line, "编号", Long.toString(row.id),
                        "货币 id 必须是正整数：0 与负数会和「查不到」撞车"));
            }
            if (row.name == null || row.name.isBlank()) {
                problems.add(rowProblem(CURRENCY, line, "名字", row.name,
                        "名字不能为空：GM 列表与日志都靠它认人"));
            }
            if (row.subType < 1 || row.subType > 3) {
                problems.add(rowProblem(CURRENCY, line, "子类", Integer.toString(row.subType),
                        "只认 1 基础 / 2 经验宝物 / 3 运营"));
            }
            if (!isFlag(row.isUsing)) {
                problems.add(rowProblem(CURRENCY, line, "上下架", Integer.toString(row.isUsing),
                        "只认 0 / 1"));
            }
            if (row.stackLimit < 0) {
                problems.add(rowProblem(CURRENCY, line, "堆叠上限", Integer.toString(row.stackLimit),
                        "不能为负；0 表示无上限"));
            }
            if (row.limit < 0) {
                problems.add(rowProblem(CURRENCY, line, "物品上限", Integer.toString(row.limit),
                        "不能为负；0 表示无上限"));
            }
            if (!isFlag(row.sendMail)) {
                problems.add(rowProblem(CURRENCY, line, "超出上限发邮件", Integer.toString(row.sendMail),
                        "只认 0 / 1"));
            }
            if (!isFlag(row.iconOnly)) {
                problems.add(rowProblem(CURRENCY, line, "仅显示物品图标", Integer.toString(row.iconOnly),
                        "只认 0 / 1"));
            }
            problems.addAll(overflowProblems(line, config));

        }

        List<Long> stuffIds = new ArrayList<>();
        List<com.zyd.game.config.gen.item.Stuff> stuffRows = tables.getTbStuff().getDataList();
        for (int i = 0; i < stuffRows.size(); i++) {
            com.zyd.game.config.gen.item.Stuff row = stuffRows.get(i);
            int line = i + 1;
            stuffIds.add(row.id);
            if (row.id <= 0) {
                problems.add(rowProblem(STUFF, line, "编号", Long.toString(row.id),
                        "材料 id 必须是正整数：0 与负数会和「查不到」撞车"));
            }
            if (row.name == null || row.name.isBlank()) {
                problems.add(rowProblem(STUFF, line, "名字", row.name,
                        "名字不能为空：GM 列表与日志都靠它认人"));
            }
            if (!isFlag(row.isUsing)) {
                problems.add(rowProblem(STUFF, line, "上下架", Integer.toString(row.isUsing),
                        "只认 0 / 1"));
            }
            if (row.stackLimit < 0) {
                problems.add(rowProblem(STUFF, line, "堆叠上限", Integer.toString(row.stackLimit),
                        "不能为负；0 表示无上限"));
            }
        }

        problems.addAll(convertTargetProblems(currencyConfigs, currencyIds, stuffIds));

        Map<String, List<Long>> idsByTable = new HashMap<>();
        idsByTable.put(CURRENCY, currencyIds);
        idsByTable.put(STUFF, stuffIds);
        problems.addAll(ItemIdOverlapRule.checkIdsByTable(idsByTable, JsonlItemCatalog.SOURCES));
        return problems;
    }

    @Override
    public void install(Tables tables) {
        // 用 replace 而不是 clear + install：热更时读方不应该看到「未装载」的窗口。
        CurrencyCatalog.replace(currencyOf(tables));
        StuffCatalog.replace(stuffOf(tables));
    }

    @Override
    public String summary(Tables tables) {
        return CURRENCY + " " + tables.getTbCurrency().getDataList().size() + " 行、"
                + STUFF + " " + tables.getTbStuff().getDataList().size() + " 行";
    }

    private static LoadedTable<CurrencyConfig> currencyOf(Tables tables) {
        List<CurrencyConfig> rows = new ArrayList<>();
        Map<String, CurrencyConfig> byKey = new LinkedHashMap<>();
        for (com.zyd.game.config.gen.item.Currency row : tables.getTbCurrency().getDataList()) {
            CurrencyConfig config = CurrencyConfig.from(row);
            rows.add(config);
            byKey.put(Long.toString(config.id()), config);
        }
        return new LoadedTable<>(CURRENCY, rows, byKey);
    }

    private static LoadedTable<StuffConfig> stuffOf(Tables tables) {
        List<StuffConfig> rows = new ArrayList<>();
        Map<String, StuffConfig> byKey = new LinkedHashMap<>();
        for (com.zyd.game.config.gen.item.Stuff row : tables.getTbStuff().getDataList()) {
            StuffConfig config = StuffConfig.from(row);
            rows.add(config);
            byKey.put(Long.toString(config.id()), config);
        }
        return new LoadedTable<>(STUFF, rows, byKey);
    }

    @Override
    public void clear() {
        CurrencyCatalog.clear();
        StuffCatalog.clear();
    }

    /**
     * 溢出三列能否组合成一条规则。
     *
     * <p>走与安装期同一个解析入口（{@link CurrencyItemSource#overflowOf}），
     * 保证「校验通过」与「装得上」是同一套判断，不会出现校验放行、安装报错的两套口径。
     */
    private static List<ConfigProblem> overflowProblems(int line, CurrencyConfig config) {
        List<ConfigProblem> problems = new ArrayList<>();
        ItemOverflowRule rule;
        try {
            rule = CurrencyItemSource.overflowOf(config);
        } catch (IllegalArgumentException e) {
            problems.add(rowProblem(CURRENCY, line, "溢出策略",
                    config.overflowPolicy() + " / " + config.overflowTarget()
                            + " / " + config.overflowRatio(), e.getMessage()));
            return problems;
        }
        if (config.limit() == 0 && rule.policy() != ItemOverflowPolicy.CLAMP) {
            problems.add(rowProblem(CURRENCY, line, "溢出策略", rule.policy().configName(),
                    "物品上限是 0（不限）却配了溢出策略：不限上限永远不会溢出，这条策略不会生效"));
        }
        return problems;
    }

    /**
     * {@code convert} 的目标必须真的存在。
     *
     * <p>目标 id 落空时，折算出来的物品在发放期查不到定义，整笔会失败 —— 而配置看起来完全正常。
     * 这里按类型分别比对，报出「目标指向哪张表、那个 id 有没有」。
     */
    private static List<ConfigProblem> convertTargetProblems(List<CurrencyConfig> configs,
                                                             List<Long> currencyIds,
                                                             List<Long> stuffIds) {
        List<ConfigProblem> problems = new ArrayList<>();
        for (int i = 0; i < configs.size(); i++) {
            CurrencyConfig config = configs.get(i);
            int line = i + 1;
            if (!config.hasOverflowPolicy()) {
                continue;
            }
            ItemOverflowRule rule;
            try {
                rule = CurrencyItemSource.overflowOf(config);
            } catch (IllegalArgumentException e) {
                // 策略本身就不合法：已在 overflowProblems 报过，这里不重复。
                continue;
            }
            if (rule.policy() != ItemOverflowPolicy.CONVERT) {
                continue;
            }
            List<Long> candidates = rule.target().type() == ItemType.CURRENCY ? currencyIds : stuffIds;
            if (!candidates.contains((long) rule.target().defineId())) {
                problems.add(rowProblem(CURRENCY, line, "折算目标", rule.target().summary(),
                        "折算目标在对应表里查不到：目标 id 必须存在于 "
                                + rule.target().type().storageName() + " 表"));
            }
        }
        return problems;
    }

    private static boolean isFlag(int value) {
        return value == 0 || value == 1;
    }

    private static ConfigProblem rowProblem(String table, int line, String column, String value,
                                            String message) {
        return new ConfigProblem("item_tb" + table + ".json", table, line, column, value, message);
    }
}
