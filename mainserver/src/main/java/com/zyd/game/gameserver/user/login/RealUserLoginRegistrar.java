package com.zyd.game.gameserver.user.login;

/** 真实玩家登录：注册成功后把用户置为已激活。 */
public class RealUserLoginRegistrar extends AbstractLoginRegistrar {

    public RealUserLoginRegistrar(com.zyd.game.engine.api.session.Session session, UserLoginParam userLoginParam) {
        super(session, userLoginParam);
    }

    @Override
    protected boolean isActivateUser() {
        return true;
    }
}
