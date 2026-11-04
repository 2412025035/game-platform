package com.zyd.game.windowbench.fleet.cmd;

import com.zyd.game.windowbench.fleet.VirtualPlayer;
import com.zyd.game.protobuf.support.ProtobufMessage;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 通用原语 {@code <send>}：发一条协议请求。
 *
 * <h2>它承担的四件事（都是为了"不写代码就能编排"）</h2>
 * <ol>
 *   <li><b>参数</b>：{@code <param name="start" type="int" value="0"/>} 子元素，
 *       值支持 {@code ${变量}}（见 {@link CommandContext}）；</li>
 *   <li><b>校验</b>：{@code expect} / {@code expectValue} 指定"成功返回码"，
 *       不匹配就抛 {@code BusinessRejectedException}（进失败分类与失败原因）；</li>
 *   <li><b>有界重试</b>：{@code retryOn} + {@code retries} + {@code intervalMs}
 *       处理"等状态落地"这一类拒绝（例如建队后回 {@code 176012} 业务未开放）；</li>
 *   <li><b>取数</b>：{@code store} / {@code storeString} 把响应字段存成变量，
 *       供后续步骤引用（例如"先建队拿到 id，再按 id 查详情"）。</li>
 * </ol>
 *
 * <h2>重试的记账口径（读报告时必须知道）</h2>
 * 有 {@code retryOn} 时，命令的执行形态是"<b>N 次探测 + 1 次收尾</b>"：
 * <ul>
 *   <li>探测（最多 {@code retries} 次）走 {@link VirtualPlayer#exchangeSetup}，
 *       <b>不计入业务请求数、业务延迟与成功率</b>。理由：探测次数由服务端
 *       状态落地速度决定，不是玩家行为 —— 把它算进去会让"等得越久吞吐越高"；</li>
 *   <li>收尾固定走一次<b>严格路径</b>（{@code exchangeExpect} 家族），
 *       它才是计入指标的那一条。所以一条 {@code <send>} 恰好贡献 1 条业务请求，
 *       与有没有重试无关 —— 这是"脚本口径不污染服务端能力"的具体做法。</li>
 * </ul>
 * 代价是"探测成功时还会再发一次同样的请求"（最多多一条）。接受这个代价是因为
 * 反过来（探测成功就直接用那条响应）会让"计入指标的请求数"随重试次数变化，
 * 那个数字就没法跨轮次比较了。
 *
 * <h2>并发约定</h2>
 * 无状态：所有字段在构造时定型且不可变；每次执行只读它们，写入只发生在
 * 传进来的 {@link CommandContext} 上。
 */
final class SendCommand implements Command {

    private static final String OWNER = "<send>";
    private static final String PARAM = "param";

    private static final Set<String> KNOWN = Set.of(
            "cmd", "expect", "expectValue", "expectIfPresent", "setup",
            "retries", "retryOn", "intervalMs", "store", "storeLong", "storeString");

    private static final Set<String> PARAM_KNOWN = Set.of("name", "type", "value");

    private final String cmd;
    /** 返回码字段名；null 表示不校验（照发，只看传输是否成功）。 */
    private final String expectField;
    private final int expectValue;
    private final boolean expectIfPresent;
    private final boolean setup;
    private final int retries;
    private final List<Integer> retryOn;
    private final long intervalMs;
    private final List<Param> params;
    private final List<Store> stores;

    SendCommand(CommandRegistry registry, Node node) {
        Attrs.rejectUnknown(node.attributes(), OWNER, KNOWN);
        this.cmd = Attrs.require(node.attributes(), "cmd", OWNER);
        this.expectField = Attrs.optional(node.attributes(), "expect", null);
        this.expectValue = Attrs.intOf(node.attributes(), "expectValue", 1);
        this.expectIfPresent = Attrs.boolOf(node.attributes(), "expectIfPresent", false, OWNER);
        this.setup = Attrs.boolOf(node.attributes(), "setup", false, OWNER);
        this.retries = Attrs.intOf(node.attributes(), "retries", 0);
        this.retryOn = Attrs.intCsv(node.attributes(), "retryOn");
        this.intervalMs = Attrs.longOf(node.attributes(), "intervalMs", 0);
        this.params = parseParams(node);
        this.stores = parseStores(node.attributes());
        validate();
    }

    @Override
    public void execute(CommandContext ctx) throws Exception {
        ProtobufMessage response = send(ctx);
        for (Store store : stores) {
            ctx.put(store.variable(), readStore(ctx, response, store));
        }
    }

    @Override
    public String describe() {
        StringBuilder out = new StringBuilder("发 ").append(cmd);
        if (expectField != null) {
            out.append("（等 ").append(expectField).append('=').append(expectValue).append('）');
        }
        if (!params.isEmpty()) {
            out.append(' ').append(params.size()).append(" 个参数");
        }
        if (!retryOn.isEmpty()) {
            out.append("，可重试码 ").append(retryOn).append(" × ").append(retries)
                    .append(" 次（每次隔 ").append(intervalMs).append("ms）");
        }
        if (!stores.isEmpty()) {
            out.append("，取数 ").append(stores);
        }
        return out.toString();
    }

    @Override
    public List<String> commands() {
        return List.of(cmd);
    }

    /**
     * 构造校验。全部在<b>加载期</b>做，不在执行期 —— 编排写错应该在"还没连服务端"时就报出来，
     * 而不是等跑到第 300 轮才发现某条命令永远不可能成功。
     */
    private void validate() {
        if ((expectIfPresent || setup || retries > 0) && expectField == null) {
            throw new IllegalArgumentException(OWNER + " 用了 expectIfPresent/setup/retries 就必须给 expect"
                    + "（没有返回码字段就没有可校验、可重试的东西），cmd=" + cmd);
        }
        if (expectIfPresent && setup) {
            throw new IllegalArgumentException(OWNER + " 不能同时给 expectIfPresent 与 setup："
                    + "前者按业务请求记账、后者按准备阶段记账，两者互斥，cmd=" + cmd);
        }
        if (retries < 0) {
            throw new IllegalArgumentException(OWNER + " 的 retries 不能为负，cmd=" + cmd);
        }
        if (retries > 0 && retryOn.isEmpty()) {
            throw new IllegalArgumentException(OWNER + " 给了 retries 却没给 retryOn："
                    + "没有可重试的返回码时重试永远不会发生（静默无效），cmd=" + cmd);
        }
        if (retries == 0 && !retryOn.isEmpty()) {
            throw new IllegalArgumentException(OWNER + " 给了 retryOn 却没给 retries："
                    + "默认不重试，这一项不会生效（静默无效），cmd=" + cmd);
        }
        if (intervalMs < 0) {
            throw new IllegalArgumentException(OWNER + " 的 intervalMs 不能为负，cmd=" + cmd);
        }
    }

    /**
     * 发请求：有 {@code retryOn} 时先做若干次不计指标的探测，最后固定走一次严格路径。
     */
    private ProtobufMessage send(CommandContext ctx) throws Exception {
        VirtualPlayer player = ctx.player();
        if (!retryOn.isEmpty()) {
            for (int probe = 0; probe < retries; probe++) {
                ProtobufMessage response = player.exchangeSetup(cmd, fill(ctx));
                if (satisfied(response)) {
                    break;
                }
                if (!retryOn.contains(response.getInt(expectField))) {
                    // 不在重试清单里：这条拒绝不是"还没等到"，重试多少次都一样。
                    // 立刻收尾，让严格路径把它按业务失败记下来并抛出真实返回码。
                    break;
                }
                if (intervalMs > 0) {
                    Thread.sleep(intervalMs);
                }
            }
        }
        return strict(ctx);
    }

    /**
     * 严格路径：计入业务指标，并按配置校验返回码。
     * <p>
     * 三种校验口径各对应一类服务端行为，选错会让报告显示"服务端坏了"而其实是脚本口径问题：
     * <ul>
     *   <li>{@code expect} —— 成功路径会写返回码，必须等于 {@code expectValue}；</li>
     *   <li>{@code expectIfPresent} —— 成功路径<b>不写</b>返回码（实测 {@code 80_16} 就是），
     *       字段缺失算成功、在场且不等于成功值才算失败；</li>
     *   <li>{@code setup} —— 每个玩家一次的前置数据准备，不计业务指标（见
     *       {@link VirtualPlayer#exchangeSetupExpect} 的说明）。</li>
     * </ul>
     */
    private ProtobufMessage strict(CommandContext ctx) throws Exception {
        VirtualPlayer player = ctx.player();
        if (setup) {
            return player.exchangeSetupExpect(cmd, fill(ctx), expectField, expectValue);
        }
        if (expectIfPresent) {
            return player.exchangeExpectIfPresent(cmd, fill(ctx), expectField, expectValue);
        }
        if (expectField != null) {
            return player.exchangeExpect(cmd, fill(ctx), expectField, expectValue);
        }
        return player.exchange(cmd, fill(ctx));
    }

    /** 探测阶段的"这条已经成功了"判定；口径必须与 {@link #strict} 一致。 */
    private boolean satisfied(ProtobufMessage response) {
        if (expectIfPresent && !response.hasValue(expectField)) {
            return true;
        }
        return response.getInt(expectField) == expectValue;
    }

    /**
     * 每次执行都新建 {@link Consumer}：参数值可能带 {@code ${变量}}，
     * 而变量是<b>每玩家、每轮</b>都可能不同的（例如 {@code ${round}}）。
     * 预先算好会得到"所有玩家所有轮用同一个值"，那正是最难发现的一类串数据。
     */
    private Consumer<ProtobufMessage> fill(CommandContext ctx) {
        if (params.isEmpty()) {
            return null;
        }
        return request -> {
            for (Param param : params) {
                param.put(request, ctx.resolve(param.rawValue()));
            }
        };
    }

    private String readStore(CommandContext ctx, ProtobufMessage response, Store store) {
        if (!response.hasValue(store.field())) {
            throw new IllegalStateException(OWNER + " 想把字段 " + store.field() + " 存进变量 "
                    + store.variable() + "，但响应里没有这个字段（cmd=" + cmd
                    + "，account=" + ctx.player().account()
                    + "）；字段名拼错或服务端这次没写它，两种都必须报出来，"
                    + "否则后续步骤会拿着空值继续跑");
        }
        return switch (store.width()) {
            case INT -> String.valueOf(response.getInt(store.field()));
            // 用 getLong 而不是 getInt：int64 字段走 getInt 会静默截断，
            // 而截断后的值仍然是个"看起来正常"的数字（队号、userId），最难查。
            case LONG -> String.valueOf(response.getLong(store.field()));
            case STRING -> response.getString(store.field());
        };
    }

    private static List<Param> parseParams(Node node) {
        List<Param> out = new ArrayList<>();
        for (Node child : node.children()) {
            if (!PARAM.equals(child.name())) {
                throw new IllegalArgumentException(OWNER + " 的子元素只能是 <param>，实际是 <"
                        + child.name() + ">（嵌套多条请求请用 <repeat> 或分段）");
            }
            Attrs.rejectUnknown(child.attributes(), "<param>", PARAM_KNOWN);
            Attrs.rejectChildren(child, "<param>");
            String name = Attrs.require(child.attributes(), "name", "<param>");
            String value = Attrs.require(child.attributes(), "value", "<param>");
            out.add(new Param(name, ParamType.of(child.attributes(), name), value));
        }
        return List.copyOf(out);
    }

    private static List<Store> parseStores(Map<String, String> attributes) {
        Set<Store> out = new LinkedHashSet<>();
        for (String spec : Attrs.csv(attributes, "store")) {
            out.add(Store.parse(spec, Store.Width.INT, "store"));
        }
        // 单列 storeLong 而不是"自动判断宽度"：proto 里 int32 与 int64 是<b>两种字段</b>，
        // 自动判断只能靠读到的值反推，而值恰好落在 int 范围时反推不出来。
        // 用 store 去读一个 int64 字段（例如 swornTeamId / requestUserId）会静默截断 ——
        // 队号一旦超过 2^31 就会变成一个不存在的队号，现象是"申请加入时目标队不存在"。
        for (String spec : Attrs.csv(attributes, "storeLong")) {
            out.add(Store.parse(spec, Store.Width.LONG, "storeLong"));
        }
        for (String spec : Attrs.csv(attributes, "storeString")) {
            out.add(Store.parse(spec, Store.Width.STRING, "storeString"));
        }
        return List.copyOf(out);
    }

    /**
     * 一个请求参数。
     *
     * @param field    报文字段名
     * @param type     类型（决定调哪个 {@code putXxx}）
     * @param rawValue 未解析的模板（可能含 {@code ${变量}}）
     */
    private record Param(String field, ParamType type, String rawValue) {

        void put(ProtobufMessage request, String value) {
            switch (type) {
                case INT -> request.putInt(field, parseInt(field, value));
                case LONG -> request.putLong(field, parseLong(field, value));
                case BOOL -> request.putBool(field, parseBool(field, value));
                case STRING -> request.putString(field, value);
                case INT_LIST -> request.putList(field, parseList(field, value, true));
                case STRING_LIST -> request.putList(field, parseList(field, value, false));
            }
        }

        private static int parseInt(String field, String value) {
            try {
                return Integer.parseInt(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("参数 " + field + " 声明为 int，但值是 '" + value + "'", e);
            }
        }

        private static long parseLong(String field, String value) {
            try {
                return Long.parseLong(value.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("参数 " + field + " 声明为 long，但值是 '" + value + "'", e);
            }
        }

        private static boolean parseBool(String field, String value) {
            String trimmed = value.trim();
            if ("true".equalsIgnoreCase(trimmed)) {
                return true;
            }
            if ("false".equalsIgnoreCase(trimmed)) {
                return false;
            }
            throw new IllegalArgumentException("参数 " + field + " 声明为 bool，但值是 '" + value + "'");
        }

        private static List<?> parseList(String field, String value, boolean asInt) {
            List<Object> out = new ArrayList<>();
            for (String part : value.split(",")) {
                String trimmed = part.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                out.add(asInt ? parseInt(field, trimmed) : trimmed);
            }
            return List.copyOf(out);
        }
    }

    /**
     * 参数类型。
     * <p>
     * <b>为什么不给 {@code type} 时默认按 int</b>：这套协议里绝大多数参数都是整数
     * （{@code start}/{@code end}/{@code requireNum}/{@code num}/{@code gridId}），
     * 强制写 {@code type="int"} 只是噪声。但"默认 int"有个陷阱 ——
     * 想发字符串却漏写 type 时会被静默当成整数发出去。所以这里对
     * "没给 type 又解析不出整数"的情况<b>直接报错</b>，而不是回退成字符串：
     * 报错信息会告诉作者补 {@code type="string"}，静默回退则会让服务端回一个
     * 看不懂的返回码。
     */
    private enum ParamType {
        INT, LONG, BOOL, STRING, INT_LIST, STRING_LIST;

        static ParamType of(Map<String, String> attributes, String field) {
            String raw = Attrs.optional(attributes, "type", null);
            if (raw == null) {
                String value = Attrs.optional(attributes, "value", null);
                if (value != null && looksLikeInt(value)) {
                    return INT;
                }
                throw new IllegalArgumentException("<param name=\"" + field + "\"> 没给 type，"
                        + "而值 '" + value + "' 不是整数；要发字符串请显式写 type=\"string\""
                        + "（可用类型: int, long, bool, string, intList, stringList）");
            }
            return switch (raw.toLowerCase(java.util.Locale.ROOT)) {
                case "int" -> INT;
                case "long" -> LONG;
                case "bool" -> BOOL;
                case "string" -> STRING;
                case "intlist" -> INT_LIST;
                case "stringlist" -> STRING_LIST;
                default -> throw new IllegalArgumentException("<param name=\"" + field + "\"> 不认识的 type="
                        + raw + "（可用: int, long, bool, string, intList, stringList）");
            };
        }

        /** 值里可能带 {@code ${变量}}，所以这里只判断"是不是纯整数"，含占位符时按 int 处理。 */
        private static boolean looksLikeInt(String value) {
            String trimmed = value.trim();
            if (trimmed.isEmpty()) {
                return false;
            }
            if (trimmed.indexOf('$') >= 0) {
                return true;
            }
            try {
                Integer.parseInt(trimmed);
                return true;
            } catch (NumberFormatException e) {
                return false;
            }
        }
    }

    /**
     * 从响应里取一个字段存成变量。
     *
     * @param variable 变量名（后续用 {@code ${variable}} 引用）
     * @param field    响应字段名
     * @param width    字段宽度：int32 / int64 / 字符串。<b>必须显式区分</b> ——
     *                 int64 走 {@code getInt} 会静默截断，而截断后的值看起来仍然正常
     */
    private record Store(String variable, String field, Width width) {

        /** 字段宽度。proto 里 int32 与 int64 是两种字段，读法不同。 */
        enum Width {
            INT, LONG, STRING
        }

        static Store parse(String spec, Width width, String owner) {
            int equals = spec.indexOf('=');
            if (equals <= 0 || equals == spec.length() - 1) {
                throw new IllegalArgumentException(owner + " 的写法是 变量名=响应字段名，实际是 '"
                        + spec + "'");
            }
            return new Store(spec.substring(0, equals).trim(), spec.substring(equals + 1).trim(), width);
        }

        @Override
        public String toString() {
            return variable + "=" + field + switch (width) {
                case INT -> "";
                case LONG -> "(long)";
                case STRING -> "(字符串)";
            };
        }
    }
}
