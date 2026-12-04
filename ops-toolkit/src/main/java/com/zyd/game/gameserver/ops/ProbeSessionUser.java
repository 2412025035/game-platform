package com.zyd.game.gameserver.ops;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.gameserver.user.UserPropBuilder;
import com.zyd.game.gameserver.zone.Zone;

/**
 * 探针用的<b>最小 User</b>：只承载「会话身份」，属性容器一律抛异常（dev 专用）。
 *
 * <p><b>为什么需要它</b>：业务踢人/离线通知把 {@code User} 当收件人传给
 * {@code sendCmdPbResponse(cmd, msg, 收件人...)} 与 {@code closeSessionAsyn(标识, reason, delay)} ——
 * 引擎按 {@code sessionIdKey} 找会话，所以<b>只要有正确的 key 就能工作</b>。
 * 探针要验证的正是这条：业务类型 {@code User}（而不是引擎的 {@code Session}）能不能当收件人。
 * 现成的 {@code SimpleUserWithProp.getSessionIdKey()} 返回 {@code null}，用它验不出来。
 *
 * <p><b>为什么不用真实 {@code UserImpl}</b>：它需要区服、属性表、DAO，构造一次就等于把整条登录链
 * 拉起来；而这里要证的只是「收件人解析」这一件事。
 *
 * <p><b>并发</b>：不可变（只读字段），可跨线程读。
 */
final class ProbeSessionUser implements User {

    private final long userId;
    private final Integer sessionIdKey;
    private final long registerTimeNS;

    ProbeSessionUser(long userId, Integer sessionIdKey, long registerTimeNS) {
        this.userId = userId;
        this.sessionIdKey = sessionIdKey;
        this.registerTimeNS = registerTimeNS;
    }

    @Override
    public Integer getSessionIdKey() {
        return sessionIdKey;
    }

    @Override
    public long getRegisterTimeNS() {
        return registerTimeNS;
    }

    @Override
    public String getIP() {
        return "127.0.0.1";
    }

    /**
     * 外部引擎口径（T06 后删除）：与自有口径一致 —— <b>编号 + 注册时间</b>。
     *
     * <p>为什么必须带注册时间：引擎的 {@code SessionImpl.identifierEquals} 就是这么比的
     * （编号会被回收重用）。只比编号会让"按 User 发消息/关会话"命中错误的会话，而且静默。
     */
    @Override
    public boolean identifierEquals(SessionIdentifier identifier) {
        return identifier != null && sessionIdKey != null
                && sessionIdKey.equals(identifier.getSessionIdKey())
                && registerTimeNS == identifier.getRegisterTimeNS();
    }

    @Override
    public Long getIdKey() {
        return userId;
    }

    @Override
    public long getId() {
        return userId;
    }

    @Override
    public Zone getZone() {
        throw new UnsupportedOperationException("探针用户不承载区服");
    }

    @Override
    public <T> T getUserPropDirectly(UserPropKey propKey) {
        throw new UnsupportedOperationException("探针用户不承载属性");
    }

    @Override
    public <T> T getUserPropMaybeNull(UserPropKey propKey) {
        throw new UnsupportedOperationException("探针用户不承载属性");
    }

    @Override
    public <T> T putUserProp(UserPropKey propKey, T propValue) {
        throw new UnsupportedOperationException("探针用户不承载属性");
    }

    @Override
    public <T> T deleteUserProp(UserPropKey propKey) {
        throw new UnsupportedOperationException("探针用户不承载属性");
    }

    @Override
    public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
        throw new UnsupportedOperationException("探针用户不承载属性");
    }

    @Override
    public String toString() {
        return "ProbeSessionUser[userId=" + userId + ", sessionIdKey=" + sessionIdKey + "]";
    }
}
