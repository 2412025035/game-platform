package com.zyd.game.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * 守住"功能按包区分清楚"这件事：包有职责说明、模块描述符与源码一致、包依赖图不新增双向边。
 *
 * <p>
 * <b>定位</b>：engine 的<b>结构守卫</b>，只在测试期运行。它不检查业务行为，
 * 只检查"重排之后有没有悄悄退回去"。
 *
 * <p>
 * <b>为什么需要它（三条都是 2026-10-10 重排时真实踩到或差点踩到的）</b>：
 * <ul>
 * <li><b>包必须有职责说明</b>：重排前 20 个包<b>一个</b> {@code package-info.java} 都没有，
 * 于是"这个包该放什么"只存在于作者脑子里。现在每个包都必须有，且必须写清
 * 定位 / 依赖方向 / 边界（内容质量靠评审，至少"有没有"由本用例强制）。</li>
 * <li><b>module-info 与源码必须一致</b>：移包时最容易漏的就是描述符里的 {@code exports}
 * （本包曾有两条重复 export 与多个缺 export，是重排工具改完名字后留下的）。</li>
 * <li><b>包依赖图不得新增双向边</b>：重排过程中就产生过一条新循环
 * （{@code log} 与 {@code core}，因为 {@code EngineLogger} 既当"日志出口"又当"启动命令"），
 * 最后靠拆类消除。重排后残留的 6 条已在 2026-10-12 全部断掉，断法见
 * {@link #DECLARED_CYCLES} 的注释 —— 所以现在<b>一条双向边都不允许</b>。</li>
 * </ul>
 *
 * <p>
 * <b>三条豁免（都不是"放水"，而是有明确判据）</b>：
 * <ul>
 * <li><b>门面包</b>（{@code com.zyd.game.engine}）与任何包之间的双向边都放行 ——
 * 它是组合根，天然认识所有层，而所有层为回调又都认识它。若不放行，每加一个处理器
 * 都要改本用例，那样的用例只会被"顺手改绿"。</li>
 * <li><b>父包与其子包</b>之间的双向边放行（例如 {@code handler} 与 {@code handler.cmd}）——
 * 子包实现父包定义的接口、父包持有子包类型，是同一层的内部形状。</li>
 * <li><b>{@code .internal} 包不导出</b>（2026-10-17 加）：它是"vendored 代码 / 内部实现"，
 * 例如 KCP 算法的移植。判据：<b>第三方算法不能成为引擎的公开契约</b> —— 上游一变，
 * 契约就得跟着变；而且它一旦被导出，消费方就会开始依赖它，再想换实现就贵了。
 * 本用例要求它<b>必须</b>不导出（反过来也要守住：把它加进 {@code exports} 会失败），
 * 但仍要求它有 {@code package-info.java} 说明来源与边界。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：只读静态状态，JUnit 默认单线程。
 */
public class PackageStructureTest {

    private static final String ROOT_PACKAGE = "com.zyd.game.engine";

    /**
     * 命名守卫要扫的源码根（{@code {模块, main|test}}）—— 全部自有模块，**新增模块时加一行**。
     *
     * <p>
     * 为什么连 actor / windowbench / engine-demo 一起扫：这条规则是"自有代码的类型名不得带
     * 外部的产品名前缀"，而"自有"的边界就是 {@code game-platform/} 下的模块，不是"engine 一个模块"。
     * 被改掉的那批类里 {@code EngineLogger} 在 engine-api —— 只扫 engine 会漏掉它，
     * 这正是"覆盖范围写窄了"的实例。
     */
    private static final List<String[]> SCOPES = Arrays.asList(
            new String[]{"actor-virtual", "main"}, new String[]{"actor-virtual", "test"},
            new String[]{"actor-pool", "main"}, new String[]{"actor-pool", "test"},
            new String[]{"engine", "main"}, new String[]{"engine", "test"},
            new String[]{"engine-api", "main"}, new String[]{"engine-api", "test"},
            new String[]{"engine-demo", "main"},
            new String[]{"windowbench", "main"}, new String[]{"windowbench", "test"});

    /**
     * 允许存在的双向边（门面包与父子包之外的全部）。
     *
     * <p>
     * <b>当前为空表：2026-10-12 把重排后残留的 6 条双向边全部断掉了</b>，断法与判据如下：
     * <ul>
     * <li>{@code core <-> config}：{@code RuntimeStatusFileCommand} / {@code StatusFileWriter}
     * 只用到端口与工作区目录两个值，改成<b>按值注入</b>（不再依赖整个 {@code EngineConfig}）；</li>
     * <li>{@code config <-> handler}：{@code MessageHandlerFactoryConfig} /
     * {@code ExtensionFactoryConfig} 描述的是<b>子系统</b>（字段类型就是处理器/扩展类型），
     * 归位到 {@code handler} / {@code extension}，{@code config} 只留 YAML 形状；</li>
     * <li>{@code message <-> session}：序号生成器是<b>会话状态</b>（{@code SessionImpl} 持有两个
     * 生成器字段），{@code MsgSeqGenerator} / {@code DefaultMsgSeqGenerator} 移入 {@code session}；</li>
     * <li>{@code event <-> session}：会话事件与事件总线接线（都携带 {@code Session}）移入
     * {@code session}，{@code event} 只留通用总线（零 session 依赖，成为最低层）；</li>
     * <li>{@code session <-> transport.tcp|websocket}：{@code SessionImpl} 对两个传输实现的引用
     * <b>只在 javadoc 的 {@code @see} 里</b>，改成全限定名后 import 边消失。</li>
     * </ul>
     *
     * <p>
     * 判据：新增一条不在本表里的双向边 → 本用例失败。要加就把它连同理由写进来，
     * 让"这个循环是有意的"变成一句有出处的话，而不是后来者的考古。
     * <b>但先想清楚能不能断</b>——上面 6 条曾经都写着"消不掉"，实际是没找到那条正确的边界。
     */
    private static final Map<String, String> DECLARED_CYCLES = new LinkedHashMap<String, String>();

    private static Path sourceRoot;
    private static Set<String> packages;
    private static Set<String> edges;
    private static Set<String> cycles;

    @BeforeClass
    public static void scanSources() throws IOException {
        sourceRoot = findSourceRoot();
        packages = new TreeSet<String>();
        edges = new TreeSet<String>();
        List<Path> files = new ArrayList<Path>();
        collect(sourceRoot, files);
        Pattern importPattern = Pattern.compile("(?m)^import\\s+(" + ROOT_PACKAGE + "\\.[\\w.]+)\\s*;");
        for (Path file : files) {
            String name = file.getFileName().toString();
            if ("module-info.java".equals(name)) {
                continue;
            }
            String relative = sourceRoot.relativize(file).toString().replace('\\', '/');
            String dir = relative.contains("/") ? relative.substring(0, relative.lastIndexOf('/')) : "";
            String owner = dir.replace('/', '.');
            packages.add(owner);
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            Matcher matcher = importPattern.matcher(text);
            while (matcher.find()) {
                String imported = matcher.group(1);
                String target = imported.substring(0, imported.lastIndexOf('.'));
                if (!target.equals(owner)) {
                    edges.add(owner + " -> " + target);
                }
            }
        }
        cycles = new TreeSet<String>();
        for (String edge : edges) {
            String[] parts = edge.split(" -> ");
            String reverse = parts[1] + " -> " + parts[0];
            if (!edges.contains(reverse) || parts[0].compareTo(parts[1]) >= 0) {
                continue;
            }
            if (isExempt(parts[0], parts[1])) {
                continue;
            }
            cycles.add(parts[0] + "|" + parts[1]);
        }
    }

    /**
     * 两条豁免（判据写在类注释里）：门面包与任何包之间的双向边放行（它是组合根）；
     * 父包与其子包之间的双向边放行（子包实现父包的接口，父包持有子包类型）。
     */
    private static boolean isExempt(String a, String b) {
        if (ROOT_PACKAGE.equals(a) || ROOT_PACKAGE.equals(b)) {
            return true;
        }
        return a.startsWith(b + ".") || b.startsWith(a + ".");
    }

    @Test
    public void everyPackageHasPackageInfo() {
        Set<String> missing = new TreeSet<String>();
        for (String pkg : packages) {
            Path dir = sourceRoot.resolve(pkg.replace('.', '/'));
            if (!Files.isRegularFile(dir.resolve("package-info.java"))) {
                missing.add(pkg);
            }
        }
        if (!missing.isEmpty()) {
            fail("以下包没有 package-info.java：" + missing
                    + System.lineSeparator()
                    + "判据：本模块的约定是「每个包都要说明它的定位、依赖方向与边界」。"
                    + "新包漏写时，这个包该放什么就只存在于作者脑子里 —— 那正是 2026-10-10 重排要解决的问题。");
        }
    }

    @Test
    public void moduleDescriptorExportsExactlyTheSourcePackages() throws IOException {
        Path moduleInfo = sourceRoot.resolve("module-info.java");
        assertTrue("找不到 module-info.java：" + moduleInfo, Files.isRegularFile(moduleInfo));
        String text = new String(Files.readAllBytes(moduleInfo), StandardCharsets.UTF_8);
        Set<String> exported = new TreeSet<String>();
        Matcher matcher = Pattern.compile("(?m)^\\s*exports\\s+([\\w.]+)\\s*;").matcher(text);
        while (matcher.find()) {
            exported.add(matcher.group(1));
        }
        Set<String> notExported = new TreeSet<String>();
        for (String pkg : packages) {
            // .internal 包是“vendored / 内部实现”，按约定【必须】不导出（模块外看不见）。
            if (!pkg.endsWith(".internal")) {
                notExported.add(pkg);
            }
        }
        notExported.removeAll(exported);
        Set<String> exportedButMissing = new TreeSet<String>(exported);
        exportedButMissing.removeAll(packages);
        Set<String> internalButExported = new TreeSet<String>();
        for (String pkg : exported) {
            if (pkg.endsWith(".internal")) {
                internalButExported.add(pkg);
            }
        }
        int expectedExports = 0;
        for (String pkg : packages) {
            if (!pkg.endsWith(".internal")) {
                expectedExports++;
            }
        }
        if (!notExported.isEmpty() || !exportedButMissing.isEmpty() || !internalButExported.isEmpty()
                || exported.size() != expectedExports) {
            fail("module-info 的 exports 与源码里的包不一致："
                    + System.lineSeparator() + "  源码有但没导出：" + notExported
                    + System.lineSeparator() + "  导出了但源码没有：" + exportedButMissing
                    + System.lineSeparator() + "  .internal 包被导出了（必须不导出）：" + internalButExported
                    + System.lineSeparator() + "  导出数 " + exported.size() + " 应为 " + expectedExports
                    + "（= 源码包数 - .internal 包数）"
                    + System.lineSeparator()
                    + "判据：移包/加包时必须同步 module-info。漏了不会编译失败，"
                    + "而是消费方在编译期报「包不可见」——排查方向会被引到消费方身上。"
                    + ".internal 是 vendored/内部实现，导出它等于把第三方算法变成公开契约。");
        }
        assertEquals("导出的包数应与源码包数（扣除 .internal）相同", expectedExports, exported.size());
    }

    @Test
    public void packageDependencyCyclesAreExactlyTheDeclaredOnes() {
        Set<String> unexpected = new TreeSet<String>(cycles);
        unexpected.removeAll(DECLARED_CYCLES.keySet());
        Set<String> stale = new TreeSet<String>(DECLARED_CYCLES.keySet());
        stale.removeAll(cycles);
        if (unexpected.isEmpty() && stale.isEmpty()) {
            return;
        }
        StringBuilder sb = new StringBuilder("包依赖双向边与登记不符：");
        for (String pair : unexpected) {
            String[] parts = pair.split("\\|");
            sb.append(System.lineSeparator()).append("  [新增] ").append(parts[0])
                    .append(" <-> ").append(parts[1]);
        }
        for (String pair : stale) {
            sb.append(System.lineSeparator()).append("  [登记了但已不存在] ").append(pair.replace('|', ' '))
                    .append("  —— 原登记理由：").append(DECLARED_CYCLES.get(pair));
        }
        sb.append(System.lineSeparator())
                .append("判据：新增双向边说明两个包的功能又混在一起了（或者只是某处 import 图省事）。")
                .append("若确实必要，把这一对连同理由加进 DECLARED_CYCLES；否则把它拆掉。");
        fail(sb.toString());
    }

    /**
     * 全仓不得再出现旧包名前缀 —— 2026-10-12 包名统一成 {@code com.zyd.game.engine}；
     * 2026-10-27 又把最后一批"外部的名字"清掉（日志器名前缀与 4 个系统属性键也从旧前缀
     * 改成了 {@code com.zyd.game.engine.*}），所以<b>白名单为空</b>：任何位置出现旧前缀都是残留。
     *
     * <p>
     * <b>为什么两种写法都要查</b>：点号形式（{@code package} / {@code import}）漏改会编译失败，
     * 好抓；但<b>斜杠形式</b>（把包名拼成路径，例如 {@code "src/main/java/<旧前缀>"}）
     * 漏改既不编译失败也不报错，只会让用例在某处报「目录不存在」——
     * 实测就漏过一次（{@code CommandStageDeclarationTest.SOURCE_ROOT}）。
     *
     * <p>
     * <b>2026-10-14 修正</b>：原来用 {@code sourceRoot.getParent().getParent()} 定位模块目录，
     * 实际得到的是 {@code src}（源码根是 {@code <module>/src/main/java}），于是 {@code testRoot}
     * 恒不存在、<b>test 源码从未被扫过</b> —— 正是本方法要防的那类「静默跳过」。
     * 现在改为按 {@code pom.xml} 定位（{@code findModuleDir()}），test 源码也纳入扫描范围。
     * 随之本用例必须跳过<b>自己</b>：它得把旧前缀写成字面量才能搜它。
     *
     * <p>
     * <b>失效条件</b>：这条守卫是旧前缀在全仓唯一的字面量出处（因为守卫必须写出它才能搜它）。
     * 若将来连这条守卫也要去掉，请先确认「旧前缀不可能被复制回来」——否则删掉它就等于
     * 把这条规则改成口头约定。
     */
    @Test
    public void noSourceStillReferencesTheOldPackageName() throws IOException {
        final String oldDotted = "com.zyd.game.mixedserver";
        final String oldSlashed = "com/zyd/game/mixedserver";

        Path moduleDir = findModuleDir();
        Path selfPath = selfSourcePath(moduleDir);
        List<Path> files = new ArrayList<Path>();
        collect(sourceRoot, files);
        Path testRoot = moduleDir.resolve("src").resolve("test").resolve("java");
        if (Files.isDirectory(testRoot)) {
            collect(testRoot, files);
        }

        List<String> problems = new ArrayList<String>();
        for (Path file : files) {
            // 本用例自己必须写出旧包名的两种字面量（含路径形式）才能搜它们，跳过它自己
            if (file.toAbsolutePath().normalize().equals(selfPath)) {
                continue;
            }
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            String relative = moduleDir.relativize(file).toString().replace('\\', '/');
            if (text.contains(oldSlashed)) {
                problems.add(relative + " 里出现了旧包名的路径写法：" + oldSlashed);
            }
            if (text.contains(oldDotted)) {
                problems.add(relative + " 里仍有旧包名 " + oldDotted);
            }
        }
        if (!problems.isEmpty()) {
            fail("改名之后仍有旧包名残留：" + System.lineSeparator() + "  " + String.join(System.lineSeparator() + "  ", problems)
                    + System.lineSeparator()
                    + "判据：全仓只允许 com.zyd.game.engine；旧前缀没有任何白名单（见本方法 javadoc）。");
        }
    }

    /**
     * 自有代码的类型名不得再带外部的产品名前缀：{@code MS}（两个英文词的缩写）与 {@code Ku}（外部那套的类名前缀）。
     *
     * <p>
     * <b>触发条件</b>：{@code game-platform/} 是从外部的工程里长出来的，包名早已改成
     * {@code com.zyd.game.engine}，但类名还留着一批 {@code MS*} 前缀 ——
     * 2026-10-14 一次改完：{@code MSConfig} 是配置组件却看不出"配什么"，
     * {@code MSHelper} 只剩一个"从 Channel 取客户端 IP"的方法，{@code MSLogo} 是启动横幅。
     * 这些前缀在本模块里<b>没有信息量</b>：看到 {@code MSConfig} 既猜不出它是什么，
     * 也猜不出它跟 {@code EngineConfig} 是什么关系 —— 名字不解释自己就等于噪声。
     *
     * <p>
     * <b>判据</b>：文件名与类型声明都不得以 {@code MS} 或 {@code Ku} + 大写字母开头。
     * 新类用"它是什么"命名（{@code EngineConfig} / {@code ChannelIpHelper} / {@code StartupBanner} /
     * {@code EventBus}）—— 旧前缀开头的类名只说明"它来自哪套旧代码"，
     * 读的人猜不出它比别的总线多做了什么。
     *
     * <p>
     * <b>运行时字符串也一起查（2026-10-14 补上）</b>：{@code MS-} 开头的<b>字符串字面量</b>
     * 同样不许出现 —— 线程名与事件总线 id 曾带着外部的产品名前缀
     * （{@code MS-ShutdownThread} / {@code MS-SessionScheduler} / {@code MS-SessionCommonEventBus}），
     * 现在的风格是 {@code <模块>-<用途>}：{@code engine-shutdown} /
     * {@code engine-session-scheduler} / {@code engine-session-common-event-bus}。
     * <b>注释里提到历史名不算违规</b>（那是"它当时叫什么"的事实），只查字面量。
     *
     * <p>
     * <b>覆盖范围</b>：全部自有模块的源码根（actor / engine / engine-api / engine-demo / windowbench）——
     * 被改掉的那批类里 {@code MSLogger} 就在 engine-api，只查 engine 会漏掉它。
     * 全仓只有这一处守这条规则；**新增自有模块时往下面的 {@code SCOPES} 加一行**。
     *
     * <p>
     * <b>敏感性验证（1:1，实测）</b>：在任意包里新建 {@code MSProbe.java}，
     * 或在现有类里加一个 {@code static class MSInner {}}，本用例立刻报出它。
     *
     * <p>
     * <b>并发约定</b>：只读源码文件，JUnit 默认单线程。
     */
    @Test
    public void noOwnSourceKeepsTheLegacyProductNamePrefix() throws IOException {
        Pattern declaration = Pattern.compile(
                "(?m)^\\s*(?:public\\s+|protected\\s+|private\\s+|static\\s+|final\\s+|abstract\\s+)*"
                        + "(?:class|interface|enum|record)\\s+((?:MS|Ku)[A-Z]\\w*)");
        // 字符串字面量里的 MS- 前缀（线程名 / 事件总线 id 这类运行时标识）
        Pattern runtimeLiteral = Pattern.compile("\"MS-[A-Za-z]");

        Path moduleDir = findModuleDir();
        Path selfPath = selfSourcePath(moduleDir);
        Path platformDir = moduleDir.getParent();
        List<Path> files = new ArrayList<Path>();
        for (String[] scope : SCOPES) {
            Path root = platformDir.resolve(scope[0]).resolve("src").resolve(scope[1]).resolve("java");
            // 故意用 assert 而不是"不存在就跳过"：跳过等于静默失效，
            // 而这条守卫的价值全在"它真的扫过"（§十四 那条旧守卫正是这么失效的）
            assertTrue("找不到要扫描的源码根（命名守卫必须覆盖全部自有模块）：" + root,
                    Files.isDirectory(root));
            collect(root, files);
        }
        assertTrue("只扫到 " + files.size() + " 个源文件，说明 SCOPES 里的源码根已失效",
                files.size() >= 350);

        List<String> problems = new ArrayList<String>();
        for (Path file : files) {
            // 本用例自身必须写出这些字面量（旧包名、MS- 前缀）才能搜它们，跳过它自己
            if (file.toAbsolutePath().normalize().equals(selfPath)) {
                continue;
            }
            String relative = platformDir.relativize(file).toString().replace('\\', '/');
            String fileName = file.getFileName().toString();
            if (!fileName.equals("package-info.java") && fileName.matches("(MS|Ku)[A-Z].*\\.java")) {
                problems.add(relative + "：文件名本身带外部的前缀（MS / Ku）");
            }
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            Matcher matcher = declaration.matcher(text);
            while (matcher.find()) {
                problems.add(relative + "：类型声明 " + matcher.group(1));
            }
            Matcher literal = runtimeLiteral.matcher(text);
            while (literal.find()) {
                int end = text.indexOf('"', literal.start() + 1);
                problems.add(relative + "：字符串字面量 "
                        + text.substring(literal.start(), end < 0 ? literal.start() + 20 : end + 1));
            }
        }
        if (!problems.isEmpty()) {
            fail("以下自有代码仍带外部的产品名前缀（MS / Ku）：" + System.lineSeparator()
                    + "  " + String.join(System.lineSeparator() + "  ", problems) + System.lineSeparator()
                    + "判据：MS / Ku 在本仓库自有代码里没有信息量 —— 类型名要自己说清是什么"
                    + "（EngineConfig / ChannelIpHelper / StartupBanner / EventBus），"
                    + "运行时字符串用 <模块>-<用途>（engine-shutdown / engine-session-scheduler）。"
                    + "注释里提到历史名（它当时叫什么）不算违规。");
        }
    }

    @Test
    public void facadePackageHoldsOnlyTheCompositionRoot() {
        // 门面包只放组合根与引擎身份：拆包前它有 17 个类、混了五件事，这条是那次拆分的判据。
        Set<String> classes = new TreeSet<String>();
        Path dir = sourceRoot.resolve(ROOT_PACKAGE.replace('.', '/'));
        try {
            for (Path file : listDirectJavaFiles(dir)) {
                classes.add(file.getFileName().toString());
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        Set<String> allowed = new TreeSet<String>(Arrays.asList(
                "GameServerEngine.java", "Version.java", "package-info.java"));
        Set<String> extra = new TreeSet<String>(classes);
        extra.removeAll(allowed);
        if (!extra.isEmpty()) {
            fail("门面包 " + ROOT_PACKAGE + " 里出现了不该在这里的类：" + extra
                    + System.lineSeparator()
                    + "判据：门面包只放组合根（GameServerEngine）与引擎身份（Version）。"
                    + "别的类请归到它功能所属的包 —— 2026-10-10 之前这里有 17 个类，"
                    + "混了生命周期骨架、观察者扩展点、控制台命令、日志出口、杂项工具五件事。");
        }
    }

    /** 只列本目录的 {@code .java}（不递归）—— 判断"这个包里有哪些类"时必须用这个。 */
    private static List<Path> listDirectJavaFiles(Path dir) throws IOException {
        List<Path> files = new ArrayList<Path>();
        if (!Files.isDirectory(dir)) {
            return files;
        }
        java.util.stream.Stream<Path> stream = Files.list(dir);
        try {
            List<Path> children = new ArrayList<Path>();
            stream.forEach(children::add);
            java.util.Collections.sort(children);
            for (Path child : children) {
                if (Files.isRegularFile(child) && child.getFileName().toString().endsWith(".java")) {
                    files.add(child);
                }
            }
        } finally {
            stream.close();
        }
        return files;
    }

    private static Path findSourceRoot() {
        Path dir = Paths.get(System.getProperty("user.dir")).toAbsolutePath();
        while (dir != null) {
            Path candidate = dir.resolve("src").resolve("main").resolve("java");
            if (Files.isDirectory(candidate.resolve(ROOT_PACKAGE.replace('.', '/')))) {
                return candidate;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("找不到 engine 的 src/main/java，起点："
                + System.getProperty("user.dir"));
    }

    /** 模块目录 = 从源码根往上第一个含 {@code pom.xml} 的目录。 */
    private static Path findModuleDir() {
        Path dir = sourceRoot;
        while (dir != null) {
            if (Files.isRegularFile(dir.resolve("pom.xml"))) {
                return dir;
            }
            dir = dir.getParent();
        }
        throw new IllegalStateException("从 " + sourceRoot + " 往上找不到含 pom.xml 的模块目录");
    }

    /**
     * 本用例自身（源码扫描类用例必须跳过它：它得写出要搜的那些字面量才能搜它们）。
     */
    private static Path selfSourcePath(Path moduleDir) {
        return moduleDir.resolve("src").resolve("test").resolve("java")
                .resolve("com/zyd/game/engine/PackageStructureTest.java").toAbsolutePath().normalize();
    }

    private static void collect(Path dir, List<Path> out) throws IOException {
        java.util.stream.Stream<Path> stream = Files.list(dir);
        try {
            List<Path> children = new ArrayList<Path>();
            stream.forEach(children::add);
            java.util.Collections.sort(children);
            for (Path child : children) {
                if (Files.isDirectory(child)) {
                    collect(child, out);
                } else if (child.getFileName().toString().endsWith(".java")) {
                    out.add(child);
                }
            }
        } finally {
            stream.close();
        }
    }
}
