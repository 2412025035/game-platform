package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.Test;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.engine.api.message.cmd.CmdRequest;
import com.zyd.game.engine.api.session.Session;
import com.zyd.game.gameserver.user.User;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;
import com.zyd.game.risk.RiskLevel;

/**
 * 守卫：分类查表、档位判定、拒绝回包、fail-open。
 *
 * <p>会话与用户是多方法接口，这里用动态代理只实现本用例关心的两个方法，
 * 避免为了一条判断写几十个空方法。
 */
public class RiskGuardTest {

    /** 注解值必须是常量表达式，所以单独声明一个只处理 {@code x} 的监听器。 */
    static final class ValueListener {
        @ListenCmdPbRequest("x")
        @CommandClass(value = CommandType.VALUE, features = {Feature.TRADE})
        public void handle() {
        }
    }

    private static RiskCommandRegistry registry() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new ValueListener());
        return registry;
    }

    /** 最小 CmdRequest：只带 cmd 与消息类型。 */
    private static CmdRequest request(String cmd) {
        return new CmdRequest() {
            @Override
            public Object getCmd() {
                return cmd;
            }

            @Override
            public byte getMessageType() {
                return 0;
            }
        };
    }

    /** 最小会话：getPropValue(User.class) 返回一个 id 固定的用户。 */
    private static Session session(long userId) {
        User user = (User) Proxy.newProxyInstance(User.class.getClassLoader(), new Class<?>[]{User.class},
                (proxy, method, args) -> method.getName().equals("getId") ? userId : null);
        return (Session) Proxy.newProxyInstance(Session.class.getClassLoader(), new Class<?>[]{Session.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("getPropValue") && args != null && args[0] == User.class) {
                        return user;
                    }
                    return null;
                });
    }

    @Test
    public void allowsNormalPlayer() {
        RiskGuard guard = new RiskGuard(registry(), userId -> RiskLevel.L0_NORMAL,
                RiskGuard.DisabledFeatureSource.none(), null);
        assertTrue(guard.allow(request("x"), session(1L)));
    }

    @Test
    public void rejectsRestrictedPlayerAndNotifies() {
        List<String> rejected = new ArrayList<>();
        RiskGuard guard = new RiskGuard(registry(), userId -> RiskLevel.L3_RESTRICT_FEATURE,
                RiskGuard.DisabledFeatureSource.none(),
                (cmd, s, level) -> rejected.add(cmd + "@" + level));
        assertFalse(guard.allow(request("x"), session(1L)));
        assertTrue(rejected.contains("x@L3_RESTRICT_FEATURE"));
    }

    @Test
    public void disabledModuleRejectsEvenAtNormalLevel() {
        RiskGuard guard = new RiskGuard(registry(), userId -> RiskLevel.L0_NORMAL,
                () -> Set.of(Feature.TRADE), null);
        assertFalse("模块被禁用时，即使档位正常也拒绝", guard.allow(request("x"), session(1L)));
    }

    @Test
    public void unclassifiedCommandPasses() {
        RiskGuard guard = new RiskGuard(new RiskCommandRegistry(), userId -> RiskLevel.L6_BAN,
                () -> Set.of(Feature.TRADE), null);
        assertTrue(guard.allow(request("unknown"), session(1L)));
    }

    @Test
    public void levelSourceFailureFailsOpen() {
        RiskGuard guard = new RiskGuard(registry(), userId -> {
            throw new IllegalStateException("cache down");
        }, RiskGuard.DisabledFeatureSource.none(), null);
        assertTrue(guard.allow(request("x"), session(1L)));
    }
}
