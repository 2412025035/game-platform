package com.zyd.game.engine;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * <b>外部的协议族前缀 {@code Xt} 不许再回到源码里</b>（2026-10-20 改名后加的守卫）。
 *
 * <h2>我为什么加这条</h2>
 * {@code Xt} 没有任何文档含义 —— 它和已被清掉的 {@code MS} 前缀一样，
 * 是外部那套产品的名字。我把这一族按"它是什么"改成了 {@code Cmd} / {@code CmdPb}：
 * 它们的本质是「带命令字（cmd）的消息」，而 {@code Pb} 只是载荷实现之一（另一个是 JSON）。
 * <p>
 * 但改名会<b>回流</b>：复制粘贴旧代码、从上游压测工具抄一段、
 * 或者在 javadoc 里顺手写个旧类型名 —— 编译都不会报错（注释里更是完全无声）。
 * 而名字一旦混用，读的人就再也分不清"这两个名字是不是同一个东西"。
 * 所以我用一条用例把"名字只有一套"钉住。
 *
 * <h2>白名单只有一处（必须留着，别删）</h2>
 * {@code enableXtPBResponseWithSeq} —— 它是 <b>YAML 配置键</b>，部署配置按它读。
 * 改键名会让线上配置静默失效（读不到就走默认值 {@code false}），
 * 这与"改类名、冻结字符串"那条判据一致（见 engine 文档 十四·一：判据是"谁在读它"）。
 * 它的字段与 Bean 访问器都在 {@code EngineConfigYaml} 里，名字必须与键一致，所以那三处也一起白名单。
 *
 * <h2>扫描范围：排除 mainserver（消费方）与 results（证据/实验）</h2>
 * 2026-10-28 起本用例跳过 {@code game-platform/mainserver}：那个模块是**外部引擎的消费方**，
 * 它的 {@code msConfig.xml} 模板必须写外部的类名（{@code ...handler.xt.} 下那几个以旧前缀开头的类），
 * 而这些名字改不了、也不该改。守卫要守的是「engine / engine-api 自己的类型名不再用外部的前缀」，
 * 把消费方算进来只会逼人把必须写的配置字符串藏起来（例如拼接构造），那是把守卫做成摆设。
 * <p>
 * 2026-11-02 起还跳过 {@code game-platform/results}：那里是**证据与一次性实验**，不是模块源码。
 * 具体踩到：T05-D 的 {@code platform-results/2026-10-30_T05-D/00-before/} 存的是「改动前」的源码快照
 * （留着可还原），它故意保留旧名字，于是被这条守卫抓住 2 处、聚合构建一直红 ——
 * 而那段没人跑全量，所以三天后才发现。判据：守卫要守的是「还会被编译的源码」。
 *
 * <h2>敏感性验证（1:1）</h2>
 * 在任意源码里写一句带旧前缀的类型名（例如在注释里写 {@code // 旧类型名 已改名}）→ 本用例报出文件名与行号；
 * 在任意源码里写一个以旧前缀的大写形式开头的常量（驼峰前缀整体大写 + 下划线）→ 同样报出
 * （2026-10-21 补：驼峰与大写是两条正则，只查前者时有 5 个 {@code CMD_…} 常量的前身一直没被发现）；
 * 删掉白名单里的配置键（把 {@code EngineConfigYaml} 的字段也改名）→ 本用例会提示
 * "白名单里那条已经不存在了"（提醒后来者：键被改掉了，线上配置会静默失效）。
 * <p>
 * <b>本文件的 javadoc 里也不许出现那个前缀</b>：我第一版就在这里写了它当例子，
 * 结果用例先把自己抓住了 —— 与其加"跳过自己"的分支，不如让例子本身不带那个字面量
 * （跳过自己的分支会让"这个文件里真的写了旧名字"永远查不出来）。
 * 补大写规则时我又踩了一次：说明文字里写了具体常量名当例子，用例立刻抓住自己。
 */
public class LegacyXtNamingTest {

    /** 外部的协议族前缀：`Xt` 后面跟标识符字符，或独立成词。 */
    private static final Pattern LEGACY_TOKEN = Pattern.compile("\\bXt[A-Za-z0-9_]");

    /**
     * 同一个前缀的<b>大写常量形式</b>（驼峰前缀整体大写 + 下划线）。
     * <p>
     * 我单独加这条，是因为 2026-10-21 发现只查驼峰形式<b>漏掉了 5 个常量</b>
     * （cmd 前缀宽度、序号字段长度那几条）—— 它们从改名那天起就一直是旧前缀，
     * 而用例全绿。判据：改名脚本按「驼峰词」写，常量是全大写，两者不是同一个正则能覆盖的。
     */
    private static final Pattern LEGACY_UPPER_TOKEN = Pattern.compile("\\bXT_[A-Z0-9_]");

    /**
     * 同一前缀的大写形式，但前缀后面<b>紧跟另一段大写字母</b>（没有下划线分隔）。
     *
     * <p>2026-12-03 补：只查「前缀后直接下划线」漏掉了 {@code XT} + {@code PB} 这种组合常量，
     * 它们从改名那天起一直带着旧前缀而用例全绿。判据同大写那条：改名脚本按驼峰词写，
     * 组合常量不是同一个正则能覆盖的。
     */
    private static final Pattern LEGACY_UPPER_GLUED_TOKEN = Pattern.compile("\\bXTPB_[A-Z0-9_]");

    /** 冻结的 YAML 配置键（含它在 POJO 里的字段/访问器名）。 */
    private static final String FROZEN_CONFIG_KEY = "enableXtPBResponseWithSeq";

    @Test
    public void noSourceUsesTheLegacyXtPrefix() throws IOException {
        Path platformRoot = findPlatformRoot();
        List<String> violations = new ArrayList<String>();
        boolean frozenKeySeen = false;

        List<Path> sources = new ArrayList<Path>();
        // 证据目录有两个名字：`platform-results/`（当前）与 `results/`（历史名）。
        // 2026-12-12 修复：这里原先只排除 `results/`，而实际目录已改叫 `platform-results/`，
        // 于是本地一带证据快照（该目录被 gitignore，CI 看不到）这条守卫就误抓快照里的旧名字。
        List<Path> evidenceRoots = List.of(
                platformRoot.resolve("platform-results"),
                platformRoot.resolve("results"));
        try (Stream<Path> stream = Files.walk(platformRoot)) {
            stream.filter(p -> p.toString().endsWith(".java"))
                    .filter(p -> !p.toString().contains("target"))
                    // 排除 mainserver：它是**消费方**，配置里必须写外部引擎的类名
                    // （`...pb_protocol.handler.xt.` 下那几个以旧前缀开头的类），
                    // 那些名字不属于本工程、也改不了。把消费方排除掉，守卫才守得住它真正要守的东西：
                    // engine / engine-api 自己的类型名不许再出现外部的前缀。
                    // 2026-10-28 由 T02 的全栈测试样例引入（它需要在 msConfig.xml 里注册 xt 协议）。
                    .filter(p -> !p.toString().contains("mainserver"))
                    // 排除 platform-results/：那里是**证据与一次性实验**，不是模块源码。
                    // 具体踩到：T05-D 的 `platform-results/2026-10-30_T05-D/00-before/` 存的是「改动前」的
                    // 源码快照（恢复用），它**故意**保留旧名字 —— 2026-11-02 跑聚合构建时被这条
                    // 守卫抓住 2 处，于是整个聚合构建红了三天没人发现（因为那段时间没人跑全量）。
                    // 判据：守卫要守的是「还会被编译的源码」；把证据目录算进来，只会逼人不敢留证据，
                    // 或者把证据改成 .txt（那就失去了「可直接还原」的价值）。
                    .filter(p -> evidenceRoots.stream().noneMatch(p::startsWith))
                    .forEach(sources::add);
        }
        assertTrue("没扫到任何源码（路径推断错了？）：" + platformRoot, sources.size() > 100);

        for (Path source : sources) {
            String text = Files.readString(source, StandardCharsets.UTF_8);
            if (text.contains(FROZEN_CONFIG_KEY)) {
                frozenKeySeen = true;
                // 冻结键本身含 "Xt"，先把它从待检文本里摘掉，再查别的残留。
                text = text.replace(FROZEN_CONFIG_KEY, "");
            }
            Matcher matcher = LEGACY_TOKEN.matcher(text);
            while (matcher.find()) {
                int line = lineOf(text, matcher.start());
                violations.add(platformRoot.relativize(source) + ":" + line + " → " + tokenAt(text, matcher.start()));
            }
            Matcher upperMatcher = LEGACY_UPPER_TOKEN.matcher(text);
            while (upperMatcher.find()) {
                int line = lineOf(text, upperMatcher.start());
                violations.add(platformRoot.relativize(source) + ":" + line + " → " + tokenAt(text, upperMatcher.start()));
            }
            Matcher gluedMatcher = LEGACY_UPPER_GLUED_TOKEN.matcher(text);
            while (gluedMatcher.find()) {
                int line = lineOf(text, gluedMatcher.start());
                violations.add(platformRoot.relativize(source) + ":" + line + " → " + tokenAt(text, gluedMatcher.start()));
            }
        }

        if (!violations.isEmpty()) {
            fail("源码里又出现了外部的协议族前缀 `Xt` / `XT_`（应按它是什么命名：Cmd / CmdPb）。\n"
                    + "命中 " + violations.size() + " 处，前 10 处：\n  "
                    + String.join("\n  ", violations.subList(0, Math.min(10, violations.size())))
                    + "\n白名单只有 YAML 配置键 " + FROZEN_CONFIG_KEY + "（见本用例的类注释）。");
        }
        assertTrue("白名单里的配置键 " + FROZEN_CONFIG_KEY + " 一处都没找到 —— "
                        + "如果是有意改了键名，请先确认线上配置已经迁移（否则读不到会静默走默认值），"
                        + "再一起更新本用例的白名单与 engine.yaml 的注释",
                frozenKeySeen);
    }

    /**
     * 从本模块目录往上找 game-platform 根（用例运行目录是模块根）。
     *
     * <p><b>按结构识别，不按目录名</b>（2026-11-23 修）：过去要求目录名叫 {@code game-platform}，
     * 于是把检出改名（例如 {@code platform-main}）会让这条守卫用例直接抛异常 ——
     * 而 T07 的「独立交付」恰恰允许换个目录名。现在的判据是「有 pom.xml，且 engine/ 与
     * base-util/ 子模块也在」——这三个同时存在才可能是本工程的聚合根。
     */
    private static Path findPlatformRoot() {
        Path cursor = Path.of("").toAbsolutePath();
        for (Path p = cursor; p != null; p = p.getParent()) {
            Path sibling = p.resolve("game-platform");
            if (isPlatformRoot(sibling)) {
                return sibling;
            }
            if (isPlatformRoot(p)) {
                return p;
            }
        }
        throw new IllegalStateException("找不到 game-platform 目录（从 " + cursor + " 往上找都没有"
                + "「pom.xml + engine/pom.xml + base-util/pom.xml」的聚合根）");
    }

    private static boolean isPlatformRoot(Path dir) {
        return Files.isRegularFile(dir.resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("engine").resolve("pom.xml"))
                && Files.isRegularFile(dir.resolve("base-util").resolve("pom.xml"));
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        for (int i = 0; i < offset && i < text.length(); i++) {
            if (text.charAt(i) == '\n') {
                line++;
            }
        }
        return line;
    }

    private static String tokenAt(String text, int offset) {
        int end = offset;
        while (end < text.length() && (Character.isLetterOrDigit(text.charAt(end)) || text.charAt(end) == '_')) {
            end++;
        }
        return text.substring(offset, Math.min(end, offset + 40));
    }
}
