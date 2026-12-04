package com.zyd.game.sql.console;

import org.junit.Test;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * {@link OpsDdlService} 的纯逻辑：scope 清单、脚本校验（空脚本 / 分片范围里的 USE）。
 *
 * <p>真正的「发现 + 执行」要连资源库与多实例，用例不覆盖（本机 MySQL 口令不在仓库里）；
 * 那部分与 {@code DdlBatchMain} 是同一份代码（{@code DdlTargetDiscovery} / {@code DdlExecutor}），
 * 由 ops-toolkit 自己的用例守着。
 */
public class OpsDdlServiceTest {

    private final OpsDdlService service = new OpsDdlService();

    @Test
    public void scopesComeFromDdlScope() {
        List<DdlService.ScopeInfo> scopes = service.scopes();
        DdlService.ScopeInfo user = find(scopes, "user");
        assertTrue(user.sharded());
        DdlService.ScopeInfo config = find(scopes, "config");
        assertFalse(config.sharded());
        assertEquals(List.of("platform_config"), config.databases());
    }

    @Test
    public void shardedScriptWithUseIsRejected() {
        try {
            service.run(profile(), "user", "", "USE platform_item;\ncreate table if not exists t (id int)");
            fail("分片范围里出现 USE 应当被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("USE"));
        }
    }

    @Test
    public void emptyScriptIsRejected() {
        try {
            service.run(profile(), "user", "", "   \n-- 只有注释\n");
            fail("空脚本应当被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("可执行语句"));
        }
    }

    @Test
    public void unknownScopeIsRejected() {
        try {
            service.run(profile(), "nope", "", "select 1");
            fail("未知 scope 应当被拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("nope"));
        }
    }

    private static DdlService.ScopeInfo find(List<DdlService.ScopeInfo> scopes, String value) {
        for (DdlService.ScopeInfo scope : scopes) {
            if (scope.value().equals(value)) {
                return scope;
            }
        }
        throw new AssertionError("没有 scope：" + value);
    }

    private static ConnectionProfile profile() {
        ConnectionProfile profile = new ConnectionProfile();
        profile.setId("p1");
        profile.setUrl("jdbc:mariadb://127.0.0.1:3306/resource");
        profile.setUser("u");
        profile.setPassword("p");
        return profile;
    }
}
