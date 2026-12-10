package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@link GmConfigParamService} 的用例：白名单、撤销、写后读回、已生效时长。
 *
 * <p>这些规则都是「写错不会报错，只会让线上值不对或让人以为改了」，
 * 所以每条都要有断言钉住。
 *
 * <p><b>「到期」相关的三条已删除（2026-12-10）</b>：覆盖不再有到期时刻，
 * 对应的「缺省 24 小时 / 到期不能早于现在 / 不能超过 30 天」不再存在。
 * 取而代之的是「覆盖长期生效，只能显式撤销」，以及页面上可见的「已生效多久」。
 */
class GmConfigParamServiceTest {

    private static final long NOW = 1_795_766_400_000L;

    private static final long DAY = 86_400_000L;

    private final FakeParams params = new FakeParams(NOW).base("activity", "openCost", "200");

    private static GmConfigParamProperties props(String... hotfixKeys) {
        return new GmConfigParamProperties(true, "dev", null, List.of(hotfixKeys));
    }

    private GmConfigParamService service(GmConfigParamProperties properties) {
        return new GmConfigParamService(params, params, properties, () -> NOW);
    }

    @Test
    void overrideOutsideWhitelistIsRejectedAndNothingIsWritten() {
        GmConfigParamService service = service(props("activity.dropRate"));

        HotfixNotAllowedException error = assertThrows(HotfixNotAllowedException.class,
                () -> service.override("alice", "activity", "openCost", "180", "救火"));

        assertTrue(error.getMessage().contains("不在热改白名单"),
                "消息要说清是白名单问题，而不是「参数非法」：" + error.getMessage());
        assertTrue(error.getMessage().contains("activity.dropRate"),
                "拒绝时要把「允许改哪些」告诉调用方：" + error.getMessage());
        assertEquals(0, params.overrideCalls, "被拒的请求一个字节都不该写");
    }

    @Test
    void emptyWhitelistRejectsEverything() {
        GmConfigParamService service = service(props());

        assertThrows(HotfixNotAllowedException.class,
                () -> service.override("alice", "activity", "openCost", "180", "救火"));
        assertEquals(0, params.overrideCalls, "白名单为空 = 一个都不许改（默认安全）");
    }

    @Test
    void overrideIsPermanentAndCarriesSourceInfo() {
        GmConfigParamService service = service(props("activity.openCost"));

        GmConfigParamView view = service.override("alice", "activity", "openCost", "180", "救火");

        assertEquals("180", view.effectiveValue());
        assertEquals("alice", view.operator(), "操作员必须来自认证会话");
        assertTrue(view.overridden());
        assertEquals("200", view.baseValue(), "base 要能读到，页面才能显示 base → 覆盖");
        assertEquals("救火", view.reason());
        assertTrue(view.overrideAtMs() != null && view.overrideAtMs() > 0,
                "写入时刻要留下（页面的「已生效多久」与审计都靠它）");
        assertTrue(view.overrideAgeMs() != null && view.overrideAgeMs() >= 0,
                "要有「已生效多久」这个可读的量，否则「忘了撤销」看不出来");
    }

    @Test
    void tooLongReasonIsRejected() {
        GmConfigParamService service = service(props("activity.openCost"));
        String reason = "x".repeat(256);

        assertThrows(IllegalArgumentException.class,
                () -> service.override("alice", "activity", "openCost", "180", reason));
        assertEquals(0, params.overrideCalls, "超列宽的原因要在入口拒掉，不能等数据库截断");
    }

    @Test
    void nullValueIsRejectedButEmptyStringIsAllowed() {
        GmConfigParamService service = service(props("activity.openCost"));

        assertThrows(IllegalArgumentException.class,
                () -> service.override("alice", "activity", "openCost", null, ""));
        assertEquals(0, params.overrideCalls);

        GmConfigParamView view = service.override("alice", "activity", "openCost", "", "清空");
        assertEquals("", view.effectiveValue(), "空串是合法的值（与「没设过」不同）");
    }

    @Test
    void revokeRestoresBase() {
        params.override("activity", "openCost", "180", "bob");
        GmConfigParamService service = service(props("activity.openCost"));

        GmConfigParamView view = service.revoke("activity", "openCost");

        assertFalse(view.overridden());
        assertEquals("200", view.effectiveValue(), "撤销后回到 base");
        assertNull(view.operator(), "没有覆盖时不该有来源字段");
        assertNull(view.overrideAgeMs(), "没有覆盖时也没有「已生效多久」");
    }

    @Test
    void revokeIsAllowedEvenWhenKeyLeftTheWhitelist() {
        // 键被从白名单里移除，而它的旧覆盖还在 —— 禁止撤销等于让那条覆盖永远生效，
        // 那是最坏的结果。所以撤销不看白名单。
        params.override("activity", "openCost", "180", "bob");
        GmConfigParamService service = service(props());

        GmConfigParamView view = service.revoke("activity", "openCost");

        assertFalse(view.overridden());
        assertEquals(1, params.revokeCalls);
    }

    @Test
    void revokeWithoutActiveOverrideIsReported() {
        GmConfigParamService service = service(props("activity.openCost"));

        NoActiveOverrideException error = assertThrows(NoActiveOverrideException.class,
                () -> service.revoke("activity", "openCost"));
        assertTrue(error.getMessage().contains("没有生效的覆盖"), error.getMessage());
    }

    @Test
    void listFiltersByTableAndMarksWhitelist() {
        params.base("shop", "refreshHour", "4");
        GmConfigParamService service = service(props("activity.openCost"));

        List<GmConfigParamView> all = service.list(null);
        assertEquals(2, all.size(), "不给 table 就是全部");
        assertEquals("activity", all.get(0).table(), "按 (表, 键) 升序");
        assertTrue(all.get(0).hotfixAllowed(), "白名单内的键要标出来（页面据此决定能不能改）");
        assertFalse(all.get(1).hotfixAllowed());

        List<GmConfigParamView> onlyShop = service.list("shop");
        assertEquals(1, onlyShop.size());
        assertEquals("refreshHour", onlyShop.get(0).key());
    }

    @Test
    void listShowsHowLongAnOverrideHasBeenLive() {
        // 覆盖活了多久必须能从应答里直接读出来：30 天的覆盖与 5 分钟的覆盖处置方式不同，
        // 而「只有时间戳、要人自己减」在值班时不会有人做。
        FakeParams longLived = new FakeParams(NOW - 30 * DAY).base("activity", "openCost", "200")
                .override("activity", "openCost", "180", "alice");
        GmConfigParamService service = new GmConfigParamService(
                longLived, longLived, props("activity.openCost"), () -> NOW);

        GmConfigParamView view = service.list("activity").get(0);

        assertEquals(30 * DAY, view.overrideAgeMs(), "30 天前的覆盖，年龄就是 30 天");
    }

    @Test
    void overrideWithoutBaseShowsNullBaseValue() {
        GmConfigParamService service = service(props("activity.newKey"));

        GmConfigParamView view = service.override("alice", "activity", "newKey", "1", "新开关");

        assertNull(view.baseValue(), "导出里没有这个键时 base 是 null（不是空串）");
        assertEquals("1", view.effectiveValue(), "GM 的动作必须立刻生效");
    }
}