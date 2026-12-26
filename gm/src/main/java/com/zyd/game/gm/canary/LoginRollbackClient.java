package com.zyd.game.gm.canary;

/**
 * 登录侧一键回滚客户端（调用 loginserver {@code POST /internal/canary/rollback} 关闭灰度分流）。
 */
public interface LoginRollbackClient {

    /** 是否配置了回滚地址。 */
    boolean configured();

    /**
     * 关闭登录侧灰度分流。
     *
     * @param envId    环境 id；{@code null} = 全部环境
     * @param operator 操作员（来自 GM 会话）
     * @param reason   回滚原因
     * @throws Exception 网络失败 / 非 2xx
     */
    void disableCanary(Integer envId, String operator, String reason) throws Exception;
}
