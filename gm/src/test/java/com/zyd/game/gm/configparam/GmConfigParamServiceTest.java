package com.zyd.game.gm.configparam;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * {@link GmConfigParamService} 的用例：白名单、到期时刻、撤销、写后读回。
 *
 * <p>这四条都是「写错不会报错，只会让线上值不对或让人以为改了」的规则，
 * 所以每条都要有断言钉住。
 */
class GmConfigParamServiceTest {

    private static final long NOW = 1_795_766_400_000L;

    private static final long DAY = 86_400_000L;

    private final FakeParams params = new FakeParams(NOW).base("activity", "openCost", "200");

    private static GmConfigParamProperties props(String... hotfixKeys) {
        return new GmConfigParamProperties(true, "dev", null, List.of(hotfixKeys), null, null);
    }

    private GmConfigParamService service(GmConfigParamProperties properties) {
        return new GmConfigParamService(params, params, properties, () -> NOW);
    }

    @Test
    void overrideOutsideWhitelistIsRejectedAndNothingIsWritten() {
        GmConfigParamService service = service(props("activity.dropRate"));

        HotfixNotAllowedException error = assertThrows(HotfixNotAllowedException.class,
                () -> service.override("alice", "activity", "openCost", "180", "救火", null));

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
                () -> service.override("alice", "activity", "openCost", "180", "救火", null));
        assertEquals(0, params.overrideCalls, "白名单为空 = 一个都不许改（默认安全）");
    }

    @Test
    void missingExpireFallsBackToDefaultDay() {
        GmConfigParamService service = service(props("activity.openCost"));

        GmConfigParamView view = service.override("alice", "activity", "openCost", "180", "救火", null);

        assertEquals("180", view.effectiveValue());
        assertEquals(NOW + GmConfigParamProperties.DEFAULT_EXPIRE_MS, view.expireAtMs(),
                "没给到期时刻时用默认 24 小时（不是「永不到期」）");
        assertEquals("alice", view.operator(), "操作员必须来自认证会话");
        assertTrue(view.overridden());
        assertEquals("200", view.baseValue(), "base 要能读到，页面才能显示 base → 覆盖");
    }

    @Test
    void expiredTargetIsRejected() {
        GmConfigParamService service = service(props("activity.openCost"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.override("alice", "activity", "openCost", "180", "救火", NOW));
        assertTrue(error.getMessage().contains("到期时刻必须晚于当前时刻"), error.getMessage());
        assertEquals(0, params.overrideCalls);
    }

    @Test
    void expireBeyondMaxIsRejected() {
        GmConfigParamService service = service(props("activity.openCost"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.override("alice", "activity", "openCost", "180", "救火",
                        NOW + 365 * DAY));
        assertTrue(error.getMessage().contains("超上限"),
                "没有上限时「临时」覆盖可以写成 100 年后到期，等于永久的第二套配置：" + error.getMessage());
        assertEquals(0, params.overrideCalls);
    }

    @Test
    void tooLongReasonIsRejected() {
        GmConfigParamService service = service(props("activity.openCost"));
        String reason = "x".repeat(256);

        assertThrows(IllegalArgumentException.class,
                () -> service.override("alice", "activity", "openCost", "180", reason, null));
        assertEquals(0, params.overrideCalls, "超列宽的原因要在入口拒掉，不能等数据库截断");
    }

    @Test
    void revokeRestoresBase() {
        params.override("activity", "openCost", "180", "bob", NOW + DAY);
        GmConfigParamService service = service(props("activity.openCost"));

        GmConfigParamView view = service.revoke("activity", "openCost");

        assertFalse(view.overridden());
        assertEquals("200", view.effectiveValue(), "撤销后回到 base");
        assertNull(view.operator(), "没有覆盖时不该有来源字段");
    }

    @Test
    void revokeIsAllowedEvenWhenKeyLeftTheWhitelist() {
        // 键被从白名单里移除，而它的旧覆盖还在 —— 禁止撤销等于让那条覆盖永远生效，
        // 那是最坏的结果。所以撤销不看白名单。
        params.override("activity", "openCost", "180", "bob", NOW + DAY);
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
    void overrideWithoutBaseShowsNullBaseValue() {
        GmConfigParamService service = service(props("activity.newKey"));

        GmConfigParamView view = service.override("alice", "activity", "newKey", "1", "新开关", null);

        assertNull(view.baseValue(), "导出里没有这个键时 base 是 null（不是空串）");
        assertEquals("1", view.effectiveValue(), "GM 的动作必须立刻生效");
    }
}
