package com.zyd.game.misc.item;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * <b>物品定义的文件加载器</b>：从一份纯文本配置读出「哪些 id 合法、上限多少、是否启用」。
 *
 * <h2>为什么是文件而不是数据库</h2>
 * 物品定义是<b>静态、结构固定、随版本演进</b>的配置：改一次可能几个月不动，且通常与代码
 * （新玩法要用的新物品）同一次发布。这类数据放文件能拿到 diff、评审与回滚；
 * 放数据库则相反 —— 改错了没有痕迹，还要额外的审计表，而收益（不发版改配置）现在用不上。
 *
 * <p><b>什么时候该换成数据库</b>：运营需要在不发版的情况下改上限，并且多个服要立刻同时生效。
 * 那时只需要换一个 {@link ItemCatalog} 实现，调用方（{@code ItemService}）不用动 ——
 * 接口隔离正是为了这个。
 *
 * <h2>格式</h2>
 * <pre>
 * # 注释行以 # 开头；空行忽略
 * # 每行：&lt;type&gt;.&lt;defineId&gt;=&lt;maxAmount&gt;,&lt;using&gt;[,&lt;k=v&gt;...]
 * currency.1=0,true                       # maxAmount=0 表示不限
 * prop.101=9999,true,overflow=mail        # 溢出转邮件
 * prop.102=200,true,overflow=reject       # 整笔拒收
 * prop.103=500,true,overflow=convert,target=currency.2,ratio=10   # 溢出 10 个换 1 个
 * prop.104=999,true,storage=ledger        # 用追加流水存
 * prop.105=0,false                        # 停用
 * </pre>
 *
 * <p><b>可选键</b>：{@code overflow}（clamp / mail / reject / convert，默认 clamp）、
 * {@code target}（convert 必填，形如 {@code currency.2}）、{@code ratio}（convert 必填，&gt;0）、
 * {@code storage}（row / ledger，默认 row）。
 *
 * <p><b>为什么不把这些也做成位置参数</b>：位置参数一旦加长，既有行会在「第 3 个字段」上
 * 出现歧义（convert 的目标与 storage 谁在前），而键值形式能自我说明，未知键也能直接报错。
 *
 * <h2>为什么不用 {@link java.util.Properties}</h2>
 * {@code Properties} 对重复键<b>静默取最后一个</b>：同一物品配了两行（一行上限 10、一行 0）
 * 时，谁生效取决于书写顺序，而人看到的是「两行都在」。这里逐行解析，重复即报错并给出两处行号。
 *
 * <h2>失败语义</h2>
 * 一次报出<b>全部</b>问题（文件路径 + 行号 + 原因）。配置写错必须启动期失败，
 * 不能「跳过坏行继续跑」—— 那会让某个物品悄悄没有上限。
 */
public final class ItemCatalogFile {

    /** 可选键：溢出策略。 */
    static final String KEY_OVERFLOW = "overflow";

    /** 可选键：折算目标（convert 必填）。 */
    static final String KEY_TARGET = "target";

    /** 可选键：折算比例（convert 必填）。 */
    static final String KEY_RATIO = "ratio";

    /** 可选键：存储形态。 */
    static final String KEY_STORAGE = "storage";

    /** 可选键总表（报错时列出来，免得看的人上网查）。 */
    static final Set<String> OPTIONAL_KEYS = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<>(List.of(KEY_OVERFLOW, KEY_TARGET, KEY_RATIO, KEY_STORAGE)));

    private ItemCatalogFile() {
    }

    /**
     * 读文件并解析。
     *
     * @throws UncheckedIOException     文件读不了（不存在 / 权限）
     * @throws IllegalArgumentException 内容有错（消息里带路径与行号）
     */
    public static ItemCatalog load(Path file) {
        if (file == null) {
            throw new IllegalArgumentException("物品定义文件路径不能为 null");
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("读不了物品定义文件 " + file.toAbsolutePath().normalize(), e);
        }
        return parse(lines, file);
    }

    /**
     * 解析文本行（包内可见：用例不必落盘就能钉住格式与错误信息）。
     *
     * @param lines  文本行
     * @param source 来源（只用于报错定位）
     */
    static ItemCatalog parse(List<String> lines, Path source) {
        List<String> problems = new ArrayList<>();
        Map<String, Integer> firstSeenAt = new LinkedHashMap<>();
        List<ItemDefine> defines = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            int lineNo = i + 1;
            String raw = lines.get(i);
            String line = stripComment(raw).trim();
            if (line.isEmpty()) {
                continue;
            }
            int equals = line.indexOf('=');
            if (equals <= 0 || equals == line.length() - 1) {
                problems.add("第 " + lineNo + " 行：缺少「=」，格式是 <type>.<id>=<maxAmount>,<using>");
                continue;
            }
            String key = line.substring(0, equals).trim();
            String value = line.substring(equals + 1).trim();
            Integer previous = firstSeenAt.putIfAbsent(key, Integer.valueOf(lineNo));
            if (previous != null) {
                problems.add("第 " + lineNo + " 行：「" + key + "」重复定义（第 " + previous
                        + " 行已经配过）。谁生效取决于书写顺序，必须删掉一处");
                continue;
            }
            ItemDefine define = parseOne(key, value, lineNo, problems);
            if (define != null) {
                defines.add(define);
            }
        }
        if (!problems.isEmpty()) {
            StringBuilder text = new StringBuilder("物品定义有 ").append(problems.size())
                    .append(" 处问题（文件：").append(source.toAbsolutePath().normalize()).append("）：");
            for (String problem : problems) {
                text.append(System.lineSeparator()).append("  - ").append(problem);
            }
            throw new IllegalArgumentException(text.toString());
        }
        if (defines.isEmpty()) {
            // 空文件不是「没有物品」而是「配错了路径」：真没有物品时应该连这个 -D 都不给。
            throw new IllegalArgumentException("物品定义文件里没有任何定义（" + source.toAbsolutePath().normalize()
                    + "）：确认路径指对了；确实没有物品时不要配置这个 -D");
        }
        return new SimpleItemCatalog(defines);
    }

    private static ItemDefine parseOne(String key, String value, int lineNo, List<String> problems) {
        int dot = key.lastIndexOf('.');
        if (dot <= 0 || dot == key.length() - 1) {
            problems.add("第 " + lineNo + " 行：键「" + key + "」不是 <type>.<id> 形式");
            return null;
        }
        ItemType type;
        try {
            type = ItemType.ofStorageName(key.substring(0, dot));
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：" + e.getMessage());
            return null;
        }
        int defineId;
        try {
            defineId = Integer.parseInt(key.substring(dot + 1).trim());
        } catch (NumberFormatException e) {
            problems.add("第 " + lineNo + " 行：定义 id 不是整数（" + key.substring(dot + 1) + "）");
            return null;
        }
        if (defineId <= 0) {
            problems.add("第 " + lineNo + " 行：定义 id 必须为正（" + defineId + "）");
            return null;
        }
        int comma = value.indexOf(',');
        if (comma < 0 || comma == value.length() - 1) {
            problems.add("第 " + lineNo + " 行：值「" + value + "」不是 <maxAmount>,<using> 形式");
            return null;
        }
        long maxAmount;
        try {
            maxAmount = Long.parseLong(value.substring(0, comma).trim());
        } catch (NumberFormatException e) {
            problems.add("第 " + lineNo + " 行：上限不是整数（" + value.substring(0, comma) + "）");
            return null;
        }
        if (maxAmount < 0) {
            problems.add("第 " + lineNo + " 行：上限不能为负（0 = 不限）：" + maxAmount);
            return null;
        }

        String[] fields = value.split(",", -1);
        if (fields.length < 2) {
            problems.add("第 " + lineNo + " 行：值「" + value + "」不是 <maxAmount>,<using> 形式");
            return null;
        }
        String usingText = fields[1].trim().toLowerCase(Locale.ROOT);
        boolean using;
        if ("true".equals(usingText)) {
            using = true;
        } else if ("false".equals(usingText)) {
            using = false;
        } else {
            problems.add("第 " + lineNo + " 行：using 只能是 true / false（实际「" + usingText + "」）");
            return null;
        }

        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 2; i < fields.length; i++) {
            String field = fields[i].trim();
            if (field.isEmpty()) {
                problems.add("第 " + lineNo + " 行：多了一个空字段（逗号重复？）");
                return null;
            }
            int eq = field.indexOf('=');
            if (eq <= 0 || eq == field.length() - 1) {
                problems.add("第 " + lineNo + " 行：可选字段「" + field + "」不是 key=value 形式");
                return null;
            }
            String name = field.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            if (!OPTIONAL_KEYS.contains(name)) {
                problems.add("第 " + lineNo + " 行：不认识的可选键「" + name + "」；已知键 " + OPTIONAL_KEYS);
                return null;
            }
            if (options.putIfAbsent(name, field.substring(eq + 1).trim()) != null) {
                problems.add("第 " + lineNo + " 行：可选键「" + name + "」重复");
                return null;
            }
        }

        ItemStorageMode storage;
        try {
            storage = ItemStorageMode.of(options.getOrDefault(KEY_STORAGE, "row"));
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：" + e.getMessage());
            return null;
        }

        ItemOverflowPolicy policy;
        try {
            policy = ItemOverflowPolicy.of(options.getOrDefault(KEY_OVERFLOW, "clamp"));
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：" + e.getMessage());
            return null;
        }

        ItemRef target = null;
        String targetText = options.get(KEY_TARGET);
        if (targetText != null) {
            target = parseTarget(targetText, lineNo, problems);
            if (target == null) {
                return null;
            }
        }
        long ratio = 0L;
        String ratioText = options.get(KEY_RATIO);
        if (ratioText != null) {
            try {
                ratio = Long.parseLong(ratioText);
            } catch (NumberFormatException e) {
                problems.add("第 " + lineNo + " 行：ratio 不是整数（" + ratioText + "）");
                return null;
            }
        }

        ItemOverflowRule rule;
        try {
            // 组合校验交给 ItemOverflowRule：convert 缺 target/ratio、非 convert 却给了 target，
            // 都在这里一次报出，而不是留到运行期「配了不生效」。
            rule = new ItemOverflowRule(policy, target, ratio);
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：" + e.getMessage());
            return null;
        }

        try {
            return new ItemDefine(type, defineId, maxAmount, using, storage, rule);
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：" + e.getMessage());
            return null;
        }
    }

    /** 解析折算目标 {@code <type>.<id>}。 */
    private static ItemRef parseTarget(String text, int lineNo, List<String> problems) {
        int dot = text.lastIndexOf('.');
        if (dot <= 0 || dot == text.length() - 1) {
            problems.add("第 " + lineNo + " 行：target「" + text + "」不是 <type>.<id> 形式");
            return null;
        }
        ItemType targetType;
        try {
            targetType = ItemType.ofStorageName(text.substring(0, dot));
        } catch (IllegalArgumentException e) {
            problems.add("第 " + lineNo + " 行：target 的 " + e.getMessage());
            return null;
        }
        int targetId;
        try {
            targetId = Integer.parseInt(text.substring(dot + 1).trim());
        } catch (NumberFormatException e) {
            problems.add("第 " + lineNo + " 行：target 的定义 id 不是整数（" + text.substring(dot + 1) + "）");
            return null;
        }
        if (targetId <= 0) {
            problems.add("第 " + lineNo + " 行：target 的定义 id 必须为正（" + targetId + "）");
            return null;
        }
        return new ItemRef(targetType, targetId);
    }

    /** 去掉行内注释（{@code #} 之后）与首尾空白。 */
    private static String stripComment(String line) {
        int hash = line.indexOf('#');
        return hash < 0 ? line : line.substring(0, hash);
    }
}
