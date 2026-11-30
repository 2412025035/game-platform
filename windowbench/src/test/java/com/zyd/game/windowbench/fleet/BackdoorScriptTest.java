package com.zyd.game.windowbench.fleet;

import com.zyd.game.windowbench.client.GameServerConnection;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.ProtoFixtures;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.client.TransportSelector;
import com.zyd.game.windowbench.fleet.script.BuiltinScripts;
import com.zyd.game.windowbench.fleet.sworn.Backdoor;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;
import com.zyd.game.windowbench.fleet.sworn.SwornTeamOps;
import com.zyd.game.windowbench.fleet.sworn.TeamNameGenerator;
import com.zyd.game.protobuf.support.ProtobufMessage;
import org.junit.BeforeClass;
import org.junit.Test;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static com.zyd.game.windowbench.Throws.assertThrows;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 后门准备（{@link Backdoor}）与 {@code sworn-ready} 脚本的回归。
 * <p>
 * 这一套存在的意义：让压测端用<b>养成账号</b>的方式满足业务门槛，从而<b>不必</b>去放宽共享玩法配置
 * （{@code business.xml} / {@code sworn.xml}）。后者影响任何用到它的环境、必须重启、必须还原，
 * 而养成只改玩家数据。所以"后门请求拼得对不对"值得被用例守住 ——
 * 拼错了的表现是"业务仍然被拒"，而人会先去怀疑服务端配置。
 */
public class BackdoorScriptTest {

    static {
        // 注册表在 fleet、脚本实现住在 fleet.script —— 装脚本这一步是显式的，
        // 用例在调 FleetConfig.load* / Scripts.* 之前必须先装（见 BuiltinScripts）。
        BuiltinScripts.install();
    }

    /**
     * 关卡 id 编码必须与服务端 {@code MainFbUtils.gateTitleToId} 一致。
     * <p>
     * 压测端不依赖服务端那个类（避免把业务模块拖进压测端依赖），所以是复刻实现 ——
     * 复刻就得有用例钉住，否则服务端一改编码，这里会静默错。
     * 已知锚点：{@code 1#3 → 100103}（结义 183 的 {@code chapterOpenId=61} 要求）。
     */
    @BeforeClass
    public static void assumeProtoAssets() {
        ProtoFixtures.assumeProtoAssetsAvailable();
    }

    @Test
    public void gateIdEncodingMatchesServerConvention() {
        assertEquals("1#3 → 100000 + 1×100 + 3", 100103, Backdoor.gateIdOf(1, 3));
        assertEquals("1#1", 100101, Backdoor.gateIdOf(1, 1));
        assertEquals("2#7", 100207, Backdoor.gateIdOf(2, 7));
        assertEquals("结义要求的最低关卡就是 1#3", 100103, Backdoor.SWORN_REQUIRED_GATE_ID);
        assertEquals("实际跳的关卡照抄项目机器人命令（101001 = 10#1）", 101001, Backdoor.SWORN_PREPARE_GATE_ID);
        assertEquals("101001 必须足以满足结义要求", 101001, Backdoor.gateIdOf(10, 1));
        assertEquals("结义要求的主公等级", 12, Backdoor.SWORN_REQUIRED_MAJESTY_LEVEL);

        assertThrows("章号 0 非法", IllegalArgumentException.class, () -> Backdoor.gateIdOf(0, 1));
        assertThrows("章号 1000 非法", IllegalArgumentException.class, () -> Backdoor.gateIdOf(1000, 1));
        assertThrows("关号 0 非法", IllegalArgumentException.class, () -> Backdoor.gateIdOf(1, 0));
        assertThrows("关号 100 非法", IllegalArgumentException.class, () -> Backdoor.gateIdOf(1, 100));
    }

    /**
     * 主公经验道具 id 必须与服务端配置一致。
     * <p>
     * 这条用例的价值来自一次真实失败：最初按代码里的 {@code SpecialConst.MAJESTY_EXP = 9910001}
     * 发后门请求，服务端回 {@code 299 SPECIAL_THING_DEFINE_NOT_EXIST} ——
     * 那个常量是<b>失效的死代码</b>（只被同文件里同样没人用的 {@code THING_MAJESTY_EXP} 引用），
     * 配置里的真实 id 是 {@code 9900001}。
     * <p>
     * 所以这里直接<b>读配置</b>核对：按 {@code operator="gainMajestyExp()"} 找那一条，
     * 它的 {@code id} 必须等于我们用的常量。配置一改，这条用例就会失败 ——
     * 而不是等到压测时收到一个 299 再回来翻代码。
     */
    @Test
    public void majestyExpThingIdMatchesServerConfig() throws Exception {
        java.nio.file.Path config = locateSpecialThingConfig();
        org.junit.Assume.assumeTrue("找不到 common_conf/material/specialThing.xml（"
                        + config + "），跳过配置一致性检查",
                config != null && java.nio.file.Files.isRegularFile(config));

        String xml = java.nio.file.Files.readString(config, java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("<SpecialThing\\s+id=\"(\\d+)\"[^>]*operator=\"gainMajestyExp\\(\\)\"[^>]*isUsing=\"1\"")
                .matcher(xml);
        assertTrue("配置里找不到 operator=\"gainMajestyExp()\" 且 isUsing=1 的特殊道具: " + config, matcher.find());

        int configuredId = Integer.parseInt(matcher.group(1));
        assertEquals("Backdoor 用的主公经验 id 必须与配置一致（配置是唯一事实来源）: " + config,
                configuredId, Backdoor.SPECIAL_THING_MAJESTY_EXP);
        assertEquals("特殊道具的 id 段必须是 SPECIAL_THING(99)（服务端按 id/100000 反查类型）",
                99, Backdoor.SPECIAL_THING_MAJESTY_EXP / 100_000);
    }

    /**
     * 主公经验道具 id 的编码：{@code id / 100000} 必须是 {@code SPECIAL_THING(99)}。
     * <p>
     * 服务端 {@code ThingType.getThingTypeById} 用这个规则反查类型；写错类型段的表现是
     * "道具被当成别的类型处理"，可能静默无效。
     */
    @Test
    public void majestyExpThingIdBelongsToSpecialThingType() {
        assertEquals("9900001 / 100000 = 99 = SPECIAL_THING",
                99, Backdoor.SPECIAL_THING_MAJESTY_EXP / 100_000);
    }

    /**
     * 定位 {@code common_conf/material/specialThing.xml}：从工作目录向上找 {@code server} 目录。
     * <p>
     * 找不到就跳过（{@code Assume}）而不是失败：这份配置属于服务端仓库的另一部分，
     * 在只跑压测模块的环境里可能不在。
     */
    private static java.nio.file.Path locateSpecialThingConfig() {
        java.nio.file.Path current = java.nio.file.Path.of("").toAbsolutePath();
        for (java.nio.file.Path cursor = current; cursor != null; cursor = cursor.getParent()) {
            java.nio.file.Path direct = cursor.resolve("common_conf/material/specialThing.xml");
            if (java.nio.file.Files.isRegularFile(direct)) {
                return direct;
            }
            java.nio.file.Path nested = cursor.resolve("server/common_conf/material/specialThing.xml");
            if (java.nio.file.Files.isRegularFile(nested)) {
                return nested;
            }
        }
        return null;
    }

    /**
     * {@code sworn-ready} 的登录钩子必须按顺序发出两条后门请求，且字段名/取值与服务端一致。
     * <p>
     * 用替身服务器抓真实请求：这是唯一能同时验证"命令号、字段名、值格式"的办法
     * （只读代码很容易漏掉 {@code params} 这种字符串格式）。
     */
    @Test
    public void swornReadySendsBackdoorRequestsWithExpectedFields() throws Exception {
        PbCodec codec = PbCodec.load();
        List<String> backdoorParams = new CopyOnWriteArrayList<>();
        List<Integer> mainFbGateIds = new CopyOnWriteArrayList<>();

        try (StubGameServer server = StubGameServer.swornOk(codec)) {
            server.setResponder((cmd, request) -> {
                if (Backdoor.CMD_THING_ADD.equals(cmd)) {
                    backdoorParams.add(request.getString("params"));
                } else if (Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS.equals(cmd)) {
                    mainFbGateIds.add(request.getInt("targetGateId"));
                }
                ProtobufMessage ok = ProtobufMessage.create(codec.responseClass(cmd));
                ok.putInt("resultConst", 1);
                return ok;
            });

            try (PlayerFleet fleet = newFleet(server, codec, "sworn-ready", 1, 1)) {
                FleetRun run = fleet.run("backdoor-test");
                assertTrue("这一轮必须是干净的（后门 + 建队 + 读全部成功）: "
                                + run.degradationSummary(), run.isClean());
            }
        }

        assertEquals("后门加道具要发一次: " + backdoorParams, 1, backdoorParams.size());
        String params = backdoorParams.get(0);
        assertTrue("格式必须是 id:value（多件用 # 连接，同 GPAddThings）: " + params,
                params.contains(Backdoor.CURRENCY_VIP_SCORE + ":" + Backdoor.VIP_SCORE_PREPARE));
        assertTrue("必须带上主公经验（格式 id:value）: " + params,
                params.contains(Backdoor.SPECIAL_THING_MAJESTY_EXP + ":" + Backdoor.MAJESTY_EXP_FULL_LEVEL));
        assertTrue("VIP 积分必须达到 VIP 5 的门槛: " + Backdoor.VIP_SCORE_PREPARE,
                Backdoor.VIP_SCORE_PREPARE >= Backdoor.VIP_SCORE_FOR_LEVEL_5);

        assertEquals("主线跳关要发一次: " + mainFbGateIds, 1, mainFbGateIds.size());
        assertEquals("跳到的关卡必须与 Backdoor 常量一致", Backdoor.SWORN_PREPARE_GATE_ID,
                (int) mainFbGateIds.get(0));
        assertTrue("跳到的关卡必须足以满足结义要求（≥ 1#3 = 100103）: " + mainFbGateIds.get(0),
                mainFbGateIds.get(0) >= Backdoor.SWORN_REQUIRED_GATE_ID);
    }

    /**
     * VIP 门槛的数值必须与服务端 {@code vip.xml} 的"累积充值"表一致。
     * <p>
     * 这条守的是一次真实的失败：第一版照抄项目里 {@code RobotCommand_GPAddThings} 的
     * {@code 1101014:8000}，而按 {@code calcVipLevel}（{@code vipScore < values[i]} 时返回 {@code i-1}）
     * 8000 只到 <b>VIP 4</b>，建队仍被拒（{@code 176017}）。VIP 5 需要 11100。
     */
    @Test
    public void vipScoreThresholdMatchesServerConfig() throws Exception {
        java.nio.file.Path config = locateConfig("vip/vip.xml");
        org.junit.Assume.assumeTrue("找不到 common_conf/vip/vip.xml（" + config + "），跳过一致性检查",
                config != null);

        String xml = java.nio.file.Files.readString(config, java.nio.charset.StandardCharsets.UTF_8);
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("<VipPrivilege\\s+privilegeKey=\"累积充值\"[^>]*param=\"([^\"]*)\"")
                .matcher(xml);
        assertTrue("vip.xml 里找不到 privilegeKey=\"累积充值\" 的阈值行: " + config, matcher.find());

        String[] thresholds = matcher.group(1).split("\\|\\|\\|", -1);
        assertTrue("阈值表至少要覆盖到 VIP " + Backdoor.SWORN_REQUIRED_VIP_LEVEL + ": "
                        + java.util.Arrays.toString(thresholds),
                thresholds.length > Backdoor.SWORN_REQUIRED_VIP_LEVEL);
        // calcVipLevel: vipScore < values[i] 时返回 i-1 → VIP N 的门槛是 values[N]
        int levelFiveThreshold = Integer.parseInt(thresholds[Backdoor.SWORN_REQUIRED_VIP_LEVEL].trim());
        assertEquals("VIP 5 的积分门槛必须与配置一致", levelFiveThreshold, Backdoor.VIP_SCORE_FOR_LEVEL_5);
        assertTrue("实际给的积分必须高于门槛（留余量）: " + Backdoor.VIP_SCORE_PREPARE,
                Backdoor.VIP_SCORE_PREPARE > Backdoor.VIP_SCORE_FOR_LEVEL_5);
    }

    /**
     * 定位 {@code common_conf/<relative>}：从工作目录向上找。
     */
    private static java.nio.file.Path locateConfig(String relative) {
        java.nio.file.Path current = java.nio.file.Path.of("").toAbsolutePath();
        for (java.nio.file.Path cursor = current; cursor != null; cursor = cursor.getParent()) {
            java.nio.file.Path direct = cursor.resolve("common_conf").resolve(relative);
            if (java.nio.file.Files.isRegularFile(direct)) {
                return direct;
            }
            java.nio.file.Path nested = cursor.resolve("server/common_conf").resolve(relative);
            if (java.nio.file.Files.isRegularFile(nested)) {
                return nested;
            }
        }
        return null;
    }

    /**
     * {@code sworn-read} <b>不</b>应发任何后门请求 —— 它代表"账号本来就满足门槛"的生产语义。
     * <p>
     * 这条用例守的是"两个脚本的前提必须不同"：如果哪天有人把后门也写入 {@code sworn-read}，
     * 两版对比就失去意义了（而且会让人以为"这轮数字是生产语义的"）。
     */
    @Test
    public void swornReadDoesNotUseBackdoor() throws Exception {
        PbCodec codec = PbCodec.load();
        List<String> backdoorCmds = new CopyOnWriteArrayList<>();

        try (StubGameServer server = StubGameServer.swornOk(codec)) {
            server.setResponder((cmd, request) -> {
                if (Backdoor.CMD_THING_ADD.equals(cmd) || Backdoor.CMD_MAIN_FB_CHANGE_PROGRESS.equals(cmd)) {
                    backdoorCmds.add(cmd);
                }
                ProtobufMessage ok = ProtobufMessage.create(codec.responseClass(cmd));
                ok.putInt("resultConst", 1);
                return ok;
            });
            try (PlayerFleet fleet = newFleet(server, codec, "sworn-read", 1, 1)) {
                fleet.run("no-backdoor-test");
            }
        }

        assertEquals("sworn-read 不该发后门请求: " + backdoorCmds, List.of(), new ArrayList<>(backdoorCmds));
    }

    /**
     * 后门被拒（例如服务端 {@code EnableBackdoor=false} 回 {@code ILLEGAL_CMD}）时必须判成
     * 前提类退化，而不是"容量不够"。
     * <p>
     * 这条是"失败可见"的核心：如果后门失败被静默吞掉，玩家会继续跑业务、全被拒，
     * 报告只会显示一堆业务失败码，看起来像服务端坏了。
     */
    @Test
    public void rejectedBackdoorSurfacesAsSetupDegradation() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = StubGameServer.swornOk(codec)) {
            server.setResponder((cmd, request) -> {
                ProtobufMessage response = ProtobufMessage.create(codec.responseClass(cmd));
                if (Backdoor.CMD_THING_ADD.equals(cmd)) {
                    // 模拟未开 EnableBackdoor：TestHandler 回 ResultConst.ILLEGAL_CMD
                    response.putInt("resultConst", 30);
                } else {
                    response.putInt("resultConst", 1);
                }
                return response;
            });
            try (PlayerFleet fleet = newFleet(server, codec, "sworn-ready", 1, 1)) {
                FleetRun run = fleet.run("rejected-backdoor-test");
                assertTrue("后门被拒必须判成前提类退化（不是容量问题）: "
                                + run.verdictCode() + " / " + run.degradationSummary(),
                        !run.isClean() && run.setupDegraded() && !run.capacityDegraded());
                assertTrue("报告里要能看到是哪条后门被拒: " + run.metrics().failureSamples(),
                        run.metrics().failureSamples().stream()
                                .anyMatch(sample -> sample.contains(Backdoor.CMD_THING_ADD)));
            }
        }
    }

    /**
     * <b>队名字母表不能与词库拼出任何一条词</b> —— 这是本条用例存在的全部理由。
     * <p>
     * 守的是一次真实故障：旧的字母表（31 字符）能拼出词库里 <b>1900 条</b>词，
     * 其中 {@code OO} 命中了 {@code Tdra7oo}、{@code ri} 命中了 {@code Tbri7oo}。
     * 服务端 {@code TextValidator_Dictionary} 的判定是
     * {@code Character.toLowerCase(text.charAt(i))} 索引 + {@code keyWord.equalsIgnoreCase(...)}
     * 比较（大小写不敏感），所以 {@code OO} 能命中 {@code oo}。
     * 实测拒绝率 14.8%（30 万次随机采样），于是"10 个玩家 × 5 次换名全被拒"。
     * <p>
     * 为什么必须用"读词库穷举"的方式守，而不是手写一份黑名单：黑名单是<b>穷举</b>，
     * 词库改一条就失效，而且失效时没人会知道。这里换成<b>性质断言</b>：
     * "字母表里任意字符组成的字符串，都不是词库条目" —— 词库怎么改都自动成立或不成立。
     * <p>
     * 断言覆盖 <b>全部长度</b>的条目（不只是 1~2 字符）：队名最长 7 个字符，
     * 所以只有长度 ≤ 7 的条目能命中，但按全长度断言更保守 ——
     * 以后有人把队名改长也不会因此漏掉。
     * <p>
     * 另外断言字母表<b>不小于 8 个字符</b>：不能靠"把字母表缩到只剩一个字符"来通过这条用例 ——
     * 那样虽然也零冲突，但队名会全一样。
     */
    @Test
    public void nameAlphabetCannotFormShortForbiddenWords() throws Exception {
        java.nio.file.Path words = locateConfig("text/forbidden_words.txt");
        org.junit.Assume.assumeTrue("找不到 common_conf/text/forbidden_words.txt（" + words
                + "），跳过字母表一致性检查", words != null);

        // 前缀 T 也参与生成队名，所以必须一起检查
        java.util.Set<Character> alphabet = new java.util.HashSet<>();
        for (char c : TeamNameGenerator.ALPHABET) {
            alphabet.add(Character.toLowerCase(c));
        }
        alphabet.add('t');

        assertTrue("字母表太小（" + alphabet.size() + " 个字符），队名会重复到没有区分度",
                alphabet.size() >= 8);

        java.util.List<String> collisions = new java.util.ArrayList<>();
        int entries = 0;
        for (String raw : java.nio.file.Files.readAllLines(words, java.nio.charset.StandardCharsets.UTF_8)) {
            String word = raw.trim();
            if (word.isEmpty()) {
                continue;
            }
            entries++;
            boolean formable = true;
            for (char c : word.toCharArray()) {
                if (!alphabet.contains(Character.toLowerCase(c))) {
                    formable = false;
                    break;
                }
            }
            if (formable) {
                collisions.add(word);
            }
        }

        assertTrue("词库里应当有条目（否则这条用例失去意义，可能读错文件了）: " + entries, entries > 1000);
        assertEquals("这些词库条目可以完全由队名字母表拼出，生成的队名会被判敏感词（50005）。"
                        + "把涉及的字符从 TeamNameGenerator.ALPHABET 里去掉（共 " + collisions.size()
                        + " 条，只列前 20 条）: " + collisions.subList(0, Math.min(20, collisions.size())),
                java.util.List.of(), collisions);
    }

    /**
     * 端到端守一遍：真实生成 200 个队名，<b>每一个</b>都必须不被词库命中。
     * <p>
     * 上一条用例守的是"字母表这个集合的性质"，这一条守的是"生成器实际产出的字符串"——
     * 两者不等价（生成器可能拼接出字母表之外的字符，或者把长度写错）。
     * 判定逻辑是 {@code TextValidator_Dictionary} 的忠实复刻，含两处容易漏掉的细节：
     * <ul>
     *   <li>循环上界是 {@code i < len - 1}，即<b>最后一个字符不能作为匹配起点</b>；</li>
     *   <li>比较用 {@code equalsIgnoreCase}，大小写不敏感。</li>
     * </ul>
     */
    @Test
    public void generatedTeamNamesAreNeverForbidden() throws Exception {
        java.nio.file.Path words = locateConfig("text/forbidden_words.txt");
        org.junit.Assume.assumeTrue("找不到 common_conf/text/forbidden_words.txt（" + words
                + "），跳过队名检查", words != null);

        java.util.List<String> dictionary = new java.util.ArrayList<>();
        for (String raw : java.nio.file.Files.readAllLines(words, java.nio.charset.StandardCharsets.UTF_8)) {
            String word = raw.trim();
            if (!word.isEmpty()) {
                dictionary.add(word);
            }
        }

        java.util.List<String> rejected = new java.util.ArrayList<>();
        for (int i = 0; i < 200; i++) {
            String name = TeamNameGenerator.teamNameOf("swready-100000-" + i, 0);
            String hit = firstForbiddenHit(name, dictionary);
            if (hit != null) {
                rejected.add(name + " (命中 " + hit + ")");
            }
        }

        assertEquals("生成的队名不能被词库命中（服务端会回 50005）: "
                        + rejected.subList(0, Math.min(10, rejected.size())),
                java.util.List.of(), rejected);
    }

    /**
     * {@code TextValidator_Dictionary} 的忠实复刻：返回第一个命中的词库条目，没有则返回 null。
     * <p>
     * 复刻而不是调用服务端那个类，是为了不让压测端的用例依赖服务端模块；
     * 复刻就得被用例钉住 —— 所以这里刻意保留原实现的两个细节（见调用处的说明）。
     */
    private static String firstForbiddenHit(String text, java.util.List<String> dictionary) {
        for (int i = 0; i < text.length() - 1; i++) {
            for (String word : dictionary) {
                if (word.length() <= text.length() - i
                        && word.equalsIgnoreCase(text.substring(i, i + word.length()))) {
                    return word;
                }
            }
        }
        return null;
    }

    /**
     * <b>换名重试必须能真的换出不同的名字</b>：{@code salt} 要影响名字的每一位。
     * <p>
     * 守的是一次真实故障：早先的实现是
     * <pre>{@code value = hashCode(account + '#' + salt);
     * 循环 name += ALPHABET[value % len]; value /= len;}</pre>
     * 先取低位、并把低位放在名字<b>前面</b>，所以 {@code salt} 只改开头几个字符；
     * 结尾几位来自 {@code hashCode} 的高位，对所有 {@code salt} 完全相同。
     * 恰好词库命中的是结尾的 {@code oo}，于是换名重试也只能换出一模一样的后缀。
     * <p>
     * 断言方式：固定账号，跑 30 个 {@code salt}，要求名字的<b>每一个位置</b>都出现多个不同字符。
     * 这条断言在旧实现下必然失败（末尾位置只有 1 个取值）。
     */
    @Test
    public void saltVariesEveryCharacterOfTeamName() {
        int salts = 30;
        java.util.List<String> names = new java.util.ArrayList<>();
        for (int salt = 0; salt < salts; salt++) {
            names.add(TeamNameGenerator.teamNameOf("swready-100000-1", salt));
        }

        assertEquals("30 个 salt 必须产生 30 个不同的队名（同轮内队名不能重名）: " + names,
                salts, new java.util.HashSet<>(names).size());

        for (int position = 1; position < names.get(0).length(); position++) {
            java.util.Set<Character> values = new java.util.HashSet<>();
            for (String name : names) {
                values.add(name.charAt(position));
            }
            assertTrue("第 " + position + " 位只出现 " + values.size() + " 种字符（" + values
                            + "）—— salt 没有扩散到这一位，换名重试等于没换。队名样本: "
                            + names.subList(0, 3),
                    values.size() >= 5);
        }
    }

    /**
     * 队名必须符合服务端的真实长度上限，并且字符全部来自字母表（前缀 {@code T} 除外）。
     * <p>
     * 上限不是照常量名猜的：{@code SwornConstant.SWORN_TEAM_NAME_NOT_BEYOND_60} 的名字说是 60，
     * 实测用账号（24 字符）当队名会被回 {@code 176011}，真实上限是 10。
     * 这里就按实测的 10 来断言 —— 名字再长会整轮建队失败。
     */
    @Test
    public void teamNameFitsServerLengthLimit() {
        String allowed = "T" + new String(TeamNameGenerator.ALPHABET);
        for (int salt = 0; salt < 30; salt++) {
            String name = TeamNameGenerator.teamNameOf("swready-100000-" + salt, salt);
            assertTrue("队名不能超过服务端实测上限 10: " + name, name.length() <= 10);
            assertTrue("队名不能为空", name.length() > 0);
            for (char c : name.toCharArray()) {
                assertTrue("队名字符必须来自 " + allowed + ": " + c + " in " + name,
                        allowed.indexOf(c) >= 0);
            }
        }
    }

    /**
     * <b>业务未开放（176012）要等一会儿，而不是当成"没有这个功能"</b>。
     * <p>
     * 守的是 30 档扫描卡住的那次实测：`sworn-ready` 先发后门养成账号、再发 `80_2` 建队，
     * 而"后门效果被业务开放判定看到"有延迟 —— 30 个玩家并发时每次有 2~4 个玩家收到
     * `176012`（两次实测分别是 2 个和 4 个，会变），于是中途退出、整档被判成"前提类退化"，
     * 扫描停在 30 档拿不到真实承载量。
     * <p>
     * 断言的是"玩家没有中途退出"而不是"没有业务失败"：被拒的那一次是<b>真实发生的往返</b>，
     * 照实计入业务失败数才是对的（那正是报告要显示的信息）。
     * <p>
     * 另外断言"轮询确实发生过"（{@code 80_0} 收到 ≥3 次）：只断言"没退出"的话，
     * 一个"直接把 176012 当成功"的实现也能通过 —— 而那等于把真前提问题静默吞掉。
     */
    @Test(timeout = 120_000L)
    public void createTeamWaitsForBusinessToOpen() throws Exception {
        PbCodec codec = PbCodec.load();
        int players = 3;
        try (StubGameServer server = StubGameServer.swornCreateTeamOpensLate(codec, 2)) {
            try (PlayerFleet fleet = newFleet(server, codec, "sworn-ready", players, 1)) {
                FleetRun run = fleet.run("open-late");
                assertEquals("业务开放只是晚到，不该有玩家中途退出",
                        0L, run.metrics().abortedPlayers());
                assertEquals("全部玩家都应登录成功", players, run.metrics().loginsOk());
                assertTrue("那一次被拒必须被记下来（失败可见）: " + run.metrics().businessErrors(),
                        run.metrics().businessErrors() > 0);
                assertTrue("必须真的在等业务开放（每个玩家至少 3 次 80_0 轮询），实际 "
                                + server.received(SwornProtocol.CMD_INFO),
                        server.received(SwornProtocol.CMD_INFO) >= 3L * players);
            }
        }
    }

    /**
     * 但"永远不开放"必须照实失败，不能靠等待把真前提问题掩盖掉。
     * <p>
     * 与上一条成对：有界等待的意义就在于上限用完仍要暴露真实返回码。
     * 用尽后玩家退出、报告判成<b>前提类退化</b>（不是容量问题），失败原因里能看到 176012。
     * <p>
     * ⚠ 这条用例会真的等满 {@code OPEN_WAIT_BUDGET_MILLIS}（默认 10 秒）—— 这是刻意的：
     * 断言的就是"用尽预算才放弃"。改小预算会让它变快，但也会让"预算够不够"这件事失去意义。
     */
    @Test(timeout = 180_000L)
    public void createTeamGivesUpWhenBusinessNeverOpens() throws Exception {
        PbCodec codec = PbCodec.load();
        int players = 2;
        try (StubGameServer server = StubGameServer.swornCreateTeamOpensLate(codec, Integer.MAX_VALUE)) {
            try (PlayerFleet fleet = newFleet(server, codec, "sworn-ready", players, 1)) {
                FleetRun run = fleet.run("never-open");
                assertEquals("业务一直不开放时，每个玩家都该中途退出",
                        players, run.metrics().abortedPlayers());
                assertTrue("必须判成前提类退化，不是容量问题",
                        run.setupDegraded() && !run.capacityDegraded());
                assertTrue("失败原因里要能看到 176012: " + run.metrics().failureSamples(),
                        run.metrics().failureSamples().stream()
                                .anyMatch(sample -> sample.contains("176012")));
                assertTrue("失败原因要说清是「养成没生效」，不能只说「队伍还在」: "
                                + run.metrics().failureSamples(),
                        run.metrics().failureSamples().stream()
                                .anyMatch(sample -> sample.contains("养成没生效")));
            }
        }
    }

    // ---- 等待类方法（awaitBusinessOpen / awaitTeamGone）的报错文案与上界 ----

    /**
     * {@code awaitBusinessOpen} 在"业务已经开放"时<b>一次轮询就返回</b>，不多发请求。
     * <p>
     * 守的是"别把它写成每次都等一会儿"：这个方法会被稳态里的每次退队调用，
     * 无脑 sleep 会让 {@code sworn-write} 的每一轮都白等 —— 而报告上看不出任何异常，
     * 只是吞吐莫名变低。
     */
    @Test(timeout = 60_000L)
    public void awaitBusinessOpenReturnsAtOnceWhenAlreadyOpen() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, 176005)) {
            withLoggedInPlayer(server, codec, "open-now", player -> {
                SwornTeamOps.awaitBusinessOpen(player, 5_000L);
                assertEquals("已经在队外（176005）= 业务已开放，应一次轮询就返回",
                        1L, server.received(SwornProtocol.CMD_INFO));
            });
        }
    }

    /**
     * {@code awaitBusinessOpen} 会等到"业务开放判定可见"为止，并把实际等了多久打出来。
     * <p>
     * 判据是"确实发生了多次轮询且最终返回"，而不是"没抛异常"——
     * 后者在一个"只发一次就返回"的实现上也会通过，而那正是这个方法的反例。
     */
    @Test(timeout = 60_000L)
    public void awaitBusinessOpenWaitsUntilThePremiseIsVisible() throws Exception {
        PbCodec codec = PbCodec.load();
        // 前 3 次仍回 176012，第 4 次回 176005（= 开放了、且不在队里）
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, 176012, 176012, 176012, 176005)) {
            withLoggedInPlayer(server, codec, "open-later", player -> {
                SwornTeamOps.awaitBusinessOpen(player, 5_000L);
                assertEquals("要等到第 4 次轮询才看到开放", 4L, server.received(SwornProtocol.CMD_INFO));
            });
        }
    }

    /**
     * {@code awaitBusinessOpen} 用尽预算后抛出的是<b>"养成没生效"</b>，且异常消息里
     * <b>不带账号</b>（账号只进日志）。
     * <p>
     * 为什么这条必须有用例：{@code FleetMetrics} 用异常消息做失败原因的<b>去重键</b>。
     * 消息里带上账号，20 个玩家就会刷出 20 条一模一样的"新原因"，
     * 真正要看的"哪个成因"反而被淹没（这个坑在 {@code awaitTeamUsable} 上实测踩过）。
     */
    @Test(timeout = 60_000L)
    public void awaitBusinessOpenGivesUpWithTheRealReason() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, 176012)) {
            withLoggedInPlayer(server, codec, "never-open-acct", player -> {
                IllegalStateException e = assertThrows(IllegalStateException.class,
                        () -> SwornTeamOps.awaitBusinessOpen(player, 600L));
                assertTrue("要说清是「养成没生效」: " + e.getMessage(),
                        e.getMessage().contains("养成没生效"));
                assertTrue("要带上真实返回码: " + e.getMessage(),
                        e.getMessage().contains("176012"));
                assertFalse("异常消息里不能带账号（它是失败原因的去重键）: " + e.getMessage(),
                        e.getMessage().contains("never-open-acct"));
            });
        }
    }

    /**
     * <b>退队等待遇到 {@code 176012} 时，不能再报"退队没落地"</b>。
     * <p>
     * 这是 2026-09-23 正式服实测到的真缺陷的回归守卫：{@code getSwornInfo} 先查业务开放，
     * 不开放就直接返回，所以 {@code 176012} <b>根本不反映"在不在队里"</b>；
     * 而当时的报错文案把人引向 {@code 176013} 与 {@code USER_ALREADY_IN_TEAM}，
     * <b>方向完全错了</b>（真正的原因是"这个号的养成在服务端还没生效"）。
     * 实测代价：20 档多玩家交互里 2 个队员因此掉队，同组的 2 个队长又白等 20 秒。
     * <p>
     * 断言刻意包含<b>"不能出现"的那两条</b>（{@code USER_ALREADY_IN_TEAM} 与
     * {@code SWORN_TEAM_NOT_EXISTS}）：只断言"含 176012"的话，被修掉的那个写法照样能通过 ——
     * 它本来就带返回码，问题恰恰出在它把人引向了那两条错方向。
     */
    @Test(timeout = 60_000L)
    public void awaitTeamGoneDoesNotBlameTheQuitWhenBusinessIsClosed() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, 176012)) {
            withLoggedInPlayer(server, codec, "gone-closed", player -> {
                Exception e = assertThrows(Exception.class, () -> SwornTeamOps.awaitTeamGone(player));
                assertTrue("要说清是「养成没生效」: " + e.getMessage(),
                        e.getMessage().contains("养成没生效"));
                assertTrue("要带上真实返回码: " + e.getMessage(),
                        e.getMessage().contains("176012"));
                assertFalse("不能再把人引向「队号没归零 / 已在队中」那两条错方向: " + e.getMessage(),
                        e.getMessage().contains("USER_ALREADY_IN_TEAM")
                                || e.getMessage().contains("SWORN_TEAM_NOT_EXISTS"));
            });
        }
    }

    /**
     * {@code awaitTeamGone} 能挺过<b>比旧预算更长</b>的"前提延迟"。
     * <p>
     * 这是修复的正面用例，也是<b>敏感性验证</b>的靶子：旧实现只认 {@code 176005}，
     * 10 × 200ms = 2 秒用完就抛，所以替身让前 12 次轮询回 {@code 176012}（≈2.4 秒）时
     * <b>旧实现必然失败</b>（它在第 10 次就抛了）；新实现会先等前提生效
     * （{@code awaitBusinessOpen}，预算 3 秒）再继续等退队落地。
     * <p>
     * 12 这个数是<b>算出来的</b>，不是随手写的：必须落在
     * {@code (旧的 10 次, 新预算 3000ms / 200ms = 15 次)} 这个开区间里 ——
     * 少了旧实现也能过（就不是敏感性验证了），多了新实现也过不了（变成测预算而不是测修复）。
     */
    @Test(timeout = 60_000L)
    public void awaitTeamGoneSurvivesAPremiseLagLongerThanTheOldBudget() throws Exception {
        PbCodec codec = PbCodec.load();
        // 前 12 次 176012（约 2.4 秒，> 旧的 10 次预算），之后 176005（= 退队已落地）
        int[] results = new int[13];
        java.util.Arrays.fill(results, 0, 12, 176012);
        results[12] = 176005;
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, results)) {
            withLoggedInPlayer(server, codec, "gone-slow", player -> {
                SwornTeamOps.awaitTeamGone(player);
                assertTrue("必须真的等到前提生效（轮询次数要超过旧预算的 10 次）: "
                                + server.received(SwornProtocol.CMD_INFO),
                        server.received(SwornProtocol.CMD_INFO) > 10L);
            });
        }
    }

    /**
     * {@code awaitTeamGone} 用尽后的报错按返回码<b>分流</b>：{@code 176013} 要说清
     * "队伍对象已消失但 {@code swornTeamId} 没归零"（= 退队生效了一半），
     * 而不是含糊的"退队没落地"。
     * <p>
     * 这两种情况在报告里长得一模一样时，排查的人只能靠猜 —— 而它们的处理方向完全不同。
     */
    @Test(timeout = 60_000L)
    public void awaitTeamGoneExplainsTheTeamNotExistsCode() throws Exception {
        PbCodec codec = PbCodec.load();
        try (StubGameServer server = StubGameServer.swornInfoSequence(codec, 176013)) {
            withLoggedInPlayer(server, codec, "gone-176013", player -> {
                Exception e = assertThrows(Exception.class, () -> SwornTeamOps.awaitTeamGone(player));
                assertTrue("要说清 swornTeamId 没归零: " + e.getMessage(),
                        e.getMessage().contains("没归零"));
                assertTrue("要带上真实返回码: " + e.getMessage(),
                        e.getMessage().contains("176013"));
            });
        }
    }

    /**
     * 起一个虚拟玩家连到替身上并登录，交给 {@code body} 用 —— 用来直接测"等待类"方法。
     * <p>
     * 为什么需要它：{@code awaitBusinessOpen} 与 {@code awaitTeamGone} 的<b>报错文案</b>
     * 就是这次修复的核心（把"养成没生效"与"退队没落地"分开），而它们只在返回码序列
     * 不对时才走到那一步 —— 从舰队侧构造那种序列要拼一整个业务脚本，
     * 直接拿一个玩家调方法最直白，断言也能落在"报了哪句话"上。
     */
    private static void withLoggedInPlayer(StubGameServer server, PbCodec codec, String account,
                                           PlayerBody body) throws Exception {
        var factory = TransportSelector.create("websocket",
                TransportSelector.parseUri("ws://127.0.0.1:" + server.port() + StubGameServer.DEFAULT_PATH),
                1, Duration.ofSeconds(10));
        try (GameServerConnection connection = GameServerConnection.open(factory)) {
            VirtualPlayer player = new VirtualPlayer(codec, connection, new FleetMetrics(), account, 0,
                    1, "1.0.0-bench", Duration.ofSeconds(10));
            player.login();
            body.run(player);
        }
    }

    /** {@link #withLoggedInPlayer} 的回调体；允许抛异常，方便直接在里面调被测方法。 */
    @FunctionalInterface
    private interface PlayerBody {
        void run(VirtualPlayer player) throws Exception;
    }

    private static PlayerFleet newFleet(StubGameServer server, PbCodec codec, String script,
                                        int players, int iterations) {
        FleetConfig config = FleetConfig.loadDefault()
                .withPlayers(players)
                .withScript(script)
                .withIterationsPerPlayer(iterations)
                .withLoginStaggerMs(0)
                .withThinkTimeMs(0)
                .withZoneId(1)
                .withAccountPrefix("backdoor" + script.replace("-", ""))
                .withTarget("127.0.0.1", server.port(), StubGameServer.DEFAULT_PATH);
        return new PlayerFleet(config, codec, Scripts.byName(config.script()));
    }
}
