package com.zyd.game.gameserver.user;

import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.gameserver.constant.UserPropKey;
import com.zyd.game.gameserver.zone.Zone;
import com.zyd.game.gameserver.zone.ZoneService;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;

public class SimpleUserWithProp implements User {

    private final long userId;
    private final EnumMap<UserPropKey, Object> propMap = new EnumMap<>(UserPropKey.class);
    /** 串行化属性惰性构建与循环依赖检测，遵循模块禁用 {@code synchronized} 约定。 */
    private final ReentrantLock propLock = new ReentrantLock();

    public SimpleUserWithProp(long userId) {
        super();
        this.userId = userId;
    }

    @Override
    public Integer getSessionIdKey() {
        return null;
    }

    @Override
    public long getRegisterTimeNS() {
        return 0;
    }

    @Override
    public String getIP() {
        return null;
    }

    @Override
    public boolean identifierEquals(SessionIdentifier identifier) {
        return false;
    }

    @Override
    public Long getIdKey() {
        return getId();
    }

    @Override
    public long getId() {
        return userId;
    }

    @Override
    public Zone getZone() {
        return ZoneService.instance.getDefaultZone();
    }

    @Override
    public <T> T getUserPropDirectly(UserPropKey propKey) {
        return null;
    }

    @Override
    public <T> T getUserPropMaybeNull(UserPropKey propKey) {
        return null;
    }

    @Override
    public <T> T putUserProp(UserPropKey propKey, T propValue) {
        return null;
    }

    @Override
    public <T> T deleteUserProp(UserPropKey propKey) {
        return null;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
        Objects.requireNonNull(propKey);
        Objects.requireNonNull(builder);
        Object propValue = propMap.get(propKey);
        if (propValue == null) {
            propValue = _getUserPropNotNull(propKey, builder);
        }
        return (T) propValue;
    }

    private <T> Object _getUserPropNotNull(UserPropKey propKey, UserPropBuilder<T> builder) {
        propLock.lock();
        try {
            Object propValue = propMap.get(propKey);
            if (propValue == null) {
                UserPropBuildSet buildSet = (UserPropBuildSet) this.propMap.computeIfAbsent(UserPropKey.PROP_BUILD_SET, k -> new UserPropBuildSet());
                buildSet.addPropKey(propKey);
                try {
                    propValue = builder.build(this);
                    Objects.requireNonNull(propValue, String.format("<UserImpl> build prop(key=%s) must be not null!", propKey));
                    propMap.put(propKey, propValue);
                } catch (Throwable t) {
                    throw new RuntimeException(String.format("<UserImpl> build prop(key=%s) error.", propKey), t);
                } finally {
                    buildSet.removePropKey(propKey);
                }
            }
            return propValue;
        } finally {
            propLock.unlock();
        }
    }

    private static class UserPropBuildSet {
        private final EnumSet<UserPropKey> propKeySet = EnumSet.noneOf(UserPropKey.class);

        public UserPropBuildSet() {
        }

        public void addPropKey(UserPropKey propKey) {
            if (!propKeySet.add(propKey)) {
                throw new RuntimeException(String.format("<UserPropBuildSet> prop(key=%s) is building, don't build it again!", propKey));
            }
        }

        public void removePropKey(UserPropKey propKey) {
            propKeySet.remove(propKey);
        }
    }

}

