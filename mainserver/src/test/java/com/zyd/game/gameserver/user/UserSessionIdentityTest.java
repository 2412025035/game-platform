package com.zyd.game.gameserver.user;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.zone.Zone;

/**
 * {@link User} 作为<b>会话标识</b>的判据守卫（不需要外部依赖，默认构建里跑）。
 *
 * <h2>为什么这条必须测</h2>
 * 登录回包、踢人通知、离线通知都把 {@code User} 直接当收件人传给引擎。引擎按
 * 「编号 + 注册时间」匹配会话，匹配不上就<b>静默丢弃</b>。所以「同一条会话」的判据一旦错，
 * 后果是「踢不掉人 / 通知发给刚重连的新会话」，而且不报错。
 *
 * <p>这里用一个最小的 {@code User} 实现锁定两条判据：
 * ① 编号与注册时间都相同才算同一条；② {@code null} 不算同一条。
 */
public class UserSessionIdentityTest {

    @Test
    public void engineSideIdentityComparesBySessionIdKeyAndRegisterTime() {
        User user = new FakeUser(5, 1000L);

        assertTrue("编号与注册时间都相同才算同一条会话",
                user.identifierEquals(new FakeEngineIdentifier(5, 1000L)));
        assertFalse("编号相同但注册时间不同 = 编号被重用的新会话，不能算同一条",
                user.identifierEquals(new FakeEngineIdentifier(5, 2000L)));
        assertFalse("不同 sessionIdKey 不算同一条会话", user.identifierEquals(new FakeEngineIdentifier(6, 1000L)));
        assertFalse("null 不算同一条会话",
                user.identifierEquals((com.zyd.game.engine.api.session.SessionIdentifier) null));
    }

    /** 最小 User 实现：只实现本用例需要的身份方法，其余抛 UnsupportedOperationException。 */
    private static final class FakeUser implements User {

        private final long userId;
        private final long registerTimeNS;

        private FakeUser(long userId, long registerTimeNS) {
            this.userId = userId;
            this.registerTimeNS = registerTimeNS;
        }

        @Override
        public Integer getSessionIdKey() {
            return (int) userId;
        }

        @Override
        public long getRegisterTimeNS() {
            return registerTimeNS;
        }

        @Override
        public String getIP() {
            return "127.0.0.1";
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
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropDirectly(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropMaybeNull(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T putUserProp(UserPropKey propKey, T propValue) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T deleteUserProp(UserPropKey propKey) {
            throw new UnsupportedOperationException("本用例不使用");
        }

        @Override
        public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
            throw new UnsupportedOperationException("本用例不使用");
        }
    }

    private static final class FakeEngineIdentifier implements com.zyd.game.engine.api.session.SessionIdentifier {

        private final Integer sessionIdKey;
        private final long registerTimeNS;

        private FakeEngineIdentifier(int sessionIdKey, long registerTimeNS) {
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
            return null;
        }

        @Override
        public boolean identifierEquals(com.zyd.game.engine.api.session.SessionIdentifier identifier) {
            return identifier != null && sessionIdKey.equals(identifier.getSessionIdKey())
                    && registerTimeNS == identifier.getRegisterTimeNS();
        }
    }
}
