package com.zyd.game.gameserver.config.tables;

import com.zyd.game.config.runtime.ConfigManifest;
import com.zyd.game.config.runtime.ConfigTableException;
import com.zyd.game.config.runtime.ConfigTablesLoader;
import com.zyd.game.config.problem.ConfigProblem;
import com.zyd.game.gameserver.module.item.ItemConfigTables;
import com.zyd.game.gameserver.module.item.currency.CurrencyCatalog;
import com.zyd.game.gameserver.module.item.currency.CurrencyConfig;
import com.zyd.game.gameserver.module.item.currency.CurrencyItemSource;
import com.zyd.game.gameserver.module.item.stuff.StuffCatalog;
import com.zyd.game.misc.item.ItemOverflowPolicy;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * <b>内容表装载的守卫用例</b>：真实产物能装上、被改一个字节就拒绝、业务规则不通过就报全。
 *
 * <p>这几条对应三种真实事故：
 * <ul>
 *   <li>发布包被别的版本覆盖 —— 只有哈希能发现；</li>
 *   <li>热更只传了一半文件 —— 缺表必须失败，而不是「少几张表也能跑」；</li>
 *   <li>Excel 里填了越界值 —— 必须在启动期报出来并指明列名。</li>
 * </ul>
 */
public class ConfigTablesInitialTest {

    /** 仓库里的真实产物（相对 mainserver 模块目录）。 */
    private static final Path REAL_PRODUCT = Path.of("..", "common_conf", "server");

    @Test
    public void loadsRealProduct() {
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(REAL_PRODUCT, List.of("currency", "stuff"));
        assertEquals(188, loaded.tables().getTbCurrency().getDataList().size());
        assertEquals(15, loaded.tables().getTbStuff().getDataList().size());
        assertEquals(64, loaded.snapshotId().length());

        com.zyd.game.config.gen.item.Currency copper =
                loaded.tables().getTbCurrency().get(1101001L);
        assertEquals("铜钱", copper.name);
        assertEquals(1, copper.subType);

        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals("真实产物不应该有业务问题：" + problems, 0, problems.size());
    }

    @Test
    public void rejectsTamperedFile() throws IOException {
        Path dir = copyRealProduct();
        Path file = dir.resolve("item_tbstuff.json");
        byte[] bytes = Files.readAllBytes(file);
        bytes[bytes.length - 1] = (byte) (bytes[bytes.length - 1] ^ 0x01);
        Files.write(file, bytes);

        try {
            ConfigTablesLoader.load(dir);
            fail("改了一个字节仍然装载成功：哈希校验失效");
        } catch (ConfigTableException e) {
            assertTrueContains(e.getMessage(), "哈希不符");
        }
    }

    @Test
    public void rejectsMissingRequiredTable() {
        try {
            ConfigTablesLoader.load(REAL_PRODUCT, List.of("prop"));
            fail("清单里没有 prop，却装载成功");
        } catch (ConfigTableException e) {
            assertTrueContains(e.getMessage(), "没有本进程需要的表");
        }
    }

    @Test
    public void rejectsOutOfRangeSubType() throws IOException {
        Path dir = Files.createTempDirectory("cfg-bad-");
        writeProduct(dir,
                "[{\"id\":1101001,\"name\":\"x\",\"subType\":9,\"isUsing\":1,"
                        + "\"stackLimit\":0,\"limit\":0,\"sendMail\":0,\"iconOnly\":0,"
                        + "\"overflowPolicy\":\"\",\"overflowTarget\":\"\",\"overflowRatio\":0}]",
                "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals(1, problems.size());
        assertTrueContains(problems.get(0).format(), "子类");
    }

    @Test
    public void acceptsSameIdAcrossDifferentItemTypes() throws IOException {
        Path dir = Files.createTempDirectory("cfg-dup-");
        String currencyRow = "{\"id\":7,\"name\":\"c\",\"subType\":1,\"isUsing\":1,"
                + "\"stackLimit\":0,\"limit\":0,\"sendMail\":0,\"iconOnly\":0,"
                + "\"overflowPolicy\":\"\",\"overflowTarget\":\"\",\"overflowRatio\":0}";
        String stuffRow = "{\"id\":7,\"name\":\"s\",\"isUsing\":1,\"stackLimit\":0}";
        writeProduct(dir, "[" + currencyRow + "]", "[" + stuffRow + "]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        // currency 属于 CURRENCY、stuff 属于 PROP，类型不同，所以 id 相同合法。
        assertEquals(0, ItemConfigTables.INSTANCE.validate(loaded.tables()).size());
    }

    @Test
    public void rejectsUnknownOverflowPolicy() throws IOException {
        Path dir = Files.createTempDirectory("cfg-bad-policy-");
        writeProduct(dir, "[" + currencyRow(1, 100, "explode", "", 0) + "]", "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals(1, problems.size());
        assertTrueContains(problems.get(0).format(), "未知的溢出策略");
    }

    @Test
    public void rejectsConvertWithoutTargetOrRatio() throws IOException {
        Path dir = Files.createTempDirectory("cfg-bad-convert-");
        // 策略写了 convert，却没填目标：不能静默按截断走。
        writeProduct(dir, "[" + currencyRow(1, 100, "convert", "", 0) + "]", "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals(1, problems.size());
        assertTrueContains(problems.get(0).format(), "折算目标");
    }

    @Test
    public void rejectsConvertTargetThatDoesNotExist() throws IOException {
        Path dir = Files.createTempDirectory("cfg-miss-target-");
        // 目标 id 在 currency 表里不存在：折算出来的物品发放期查不到定义。
        writeProduct(dir, "[" + currencyRow(1, 100, "convert", "currency.999999", 10) + "]", "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals(1, problems.size());
        assertTrueContains(problems.get(0).format(), "查不到");
    }

    @Test
    public void rejectsOverflowPolicyWithoutLimit() throws IOException {
        Path dir = Files.createTempDirectory("cfg-no-limit-");
        // 不限上限却配了 reject：这条策略永远不会生效，属于配置错误而不是默认行为。
        writeProduct(dir, "[" + currencyRow(1, 0, "reject", "", 0) + "]", "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        List<ConfigProblem> problems = ItemConfigTables.INSTANCE.validate(loaded.tables());
        assertEquals(1, problems.size());
        assertTrueContains(problems.get(0).format(), "不限");
    }

    @Test
    public void acceptsRejectAndConvertDeclaredInConfig() throws IOException {
        Path dir = Files.createTempDirectory("cfg-ok-policy-");
        String rows = "[" + currencyRow(1, 100, "convert", "currency.2", 10) + ","
                + currencyRow(2, 0, "", "", 0) + ","
                + currencyRow(3, 100, "reject", "", 0) + "]";
        writeProduct(dir, rows, "[]");
        ConfigTablesLoader.LoadedConfig loaded =
                ConfigTablesLoader.load(dir, List.of("currency", "stuff"));
        assertEquals("三列合法时不应报问题",
                0, ItemConfigTables.INSTANCE.validate(loaded.tables()).size());
        // 校验通过 == 装得上：直接走安装期同一个解析入口，确认策略真的解析出来了。
        assertEquals(ItemOverflowPolicy.CONVERT,
                CurrencyItemSource.overflowOf(CurrencyConfig.from(
                        loaded.tables().getTbCurrency().get(1L))).policy());
        assertEquals(ItemOverflowPolicy.REJECT,
                CurrencyItemSource.overflowOf(CurrencyConfig.from(
                        loaded.tables().getTbCurrency().get(3L))).policy());
    }

    /** 造一行货币 JSON：只填校验关心的列，其余用固定值。 */
    private static String currencyRow(long id, int limit, String policy, String target, long ratio) {
        return "{\"id\":" + id + ",\"name\":\"c" + id + "\",\"subType\":1,\"isUsing\":1,"
                + "\"stackLimit\":0,\"limit\":" + limit + ",\"sendMail\":0,\"iconOnly\":0,"
                + "\"overflowPolicy\":\"" + policy + "\",\"overflowTarget\":\"" + target + "\","
                + "\"overflowRatio\":" + ratio + "}";
    }

    private static Path copyRealProduct() throws IOException {
        Path dir = Files.createTempDirectory("cfg-copy-");
        try (var stream = Files.list(REAL_PRODUCT)) {
            for (Path file : stream.toList()) {
                Files.copy(file, dir.resolve(file.getFileName().toString()));
            }
        }
        return dir;
    }

    private static void writeProduct(Path dir, String currencyJson, String stuffJson) throws IOException {
        byte[] currency = currencyJson.getBytes(StandardCharsets.UTF_8);
        byte[] stuff = stuffJson.getBytes(StandardCharsets.UTF_8);
        Files.write(dir.resolve("item_tbcurrency.json"), currency);
        Files.write(dir.resolve("item_tbstuff.json"), stuff);
        ConfigManifest.write(dir, List.of(
                new ConfigManifest.Entry("currency", "item_tbcurrency.json",
                        ConfigManifest.sha256Hex(currency), currency.length),
                new ConfigManifest.Entry("stuff", "item_tbstuff.json",
                        ConfigManifest.sha256Hex(stuff), stuff.length)));
    }

    @Test
    public void dbSourceInstallsFromMaterializedDirectory() {
        ConfigTablesInitial initial = new ConfigTablesInitial(List.of(ItemConfigTables.INSTANCE),
                new ConfigSnapshotSource() {
                    @Override
                    public Path materialize() {
                        return REAL_PRODUCT.toAbsolutePath().normalize();
                    }

                    @Override
                    public String snapshotId() {
                        return "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
                    }
                });
        initial.initial();
        assertEquals(188, CurrencyCatalog.size());
        assertEquals(15, StuffCatalog.size());
    }

    @Test
    public void dbSourceFailureStopsStartup() {
        ConfigTablesInitial initial = new ConfigTablesInitial(List.of(ItemConfigTables.INSTANCE),
                new ConfigSnapshotSource() {
                    @Override
                    public Path materialize() {
                        throw new IllegalStateException("库连不上：Connection refused");
                    }

                    @Override
                    public String snapshotId() {
                        return "";
                    }
                });
        try {
            initial.initial();
            fail("库来源失败必须让启动失败，不能静默跳过");
        } catch (IllegalStateException e) {
            assertTrueContains(e.getMessage(), "库连不上");
        }
    }

    private static void assertTrueContains(String actual, String expectedFragment) {
        if (actual == null || !actual.contains(expectedFragment)) {
            fail("期望消息里包含「" + expectedFragment + "」，实际：" + actual);
        }
    }
}
