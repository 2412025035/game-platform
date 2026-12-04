package com.zyd.game.sql.console;

import java.util.List;

/** 用例用的假 DDL 服务：不连资源库，返回预设计划与报告。 */
final class FakeDdlService implements DdlService {

    String lastScope = "";
    String lastAppScopes = "";
    String lastSql = "";

    @Override
    public List<ScopeInfo> scopes() {
        return List.of(new ScopeInfo("user", true, List.of()),
                new ScopeInfo("config", false, List.of("platform_config")));
    }

    @Override
    public PlanView plan(ConnectionProfile profile, String scope, String appScopes) {
        lastScope = scope;
        lastAppScopes = appScopes;
        return new PlanView(scope, "user".equals(scope),
                List.of(new Target("h:3306", "user_z1")), 1,
                List.of("计划：实例 1 个，库 1 个", "  h:3306（user=u）：user_z1"));
    }

    @Override
    public RunView run(ConnectionProfile profile, String scope, String appScopes, String sql) {
        lastScope = scope;
        lastAppScopes = appScopes;
        lastSql = sql;
        return new RunView(true, "结果：成功 1 / 失败 0 / 剩余未执行 0",
                List.of(new Target("h:3306", "user_z1")), null, "", List.of(), 12,
                List.of("DDL 批处理报告", "结果：成功 1 / 失败 0 / 剩余未执行 0"));
    }
}
