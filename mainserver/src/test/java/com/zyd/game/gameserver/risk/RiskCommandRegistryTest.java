package com.zyd.game.gameserver.risk;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Set;

import org.junit.Test;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.gameserver.user.UserCommandListeners;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;

/** 登记表：类级默认 + 方法级覆盖，标签与模块，未标注不入表。 */
public class RiskCommandRegistryTest {

    /** 类级默认 VALUE，方法级各写例外。 */
    @CommandClass(value = CommandType.VALUE, features = {Feature.TRADE})
    static final class Sample {
        @ListenCmdPbRequest("t_1")
        @CommandClass(value = CommandType.VALUE, tags = {"trade", "market"})
        public void trade() {
        }

        @ListenCmdPbRequest("t_2")
        public void inheritsClassLevel() {
        }

        @ListenCmdPbRequest("t_3")
        @CommandClass(CommandType.READ)
        public void read() {
        }

        public void notACommand() {
        }
    }

    /** 完全没有类级注解的监听器。 */
    static final class Unclassified {
        @ListenCmdPbRequest("t_9")
        public void handle() {
        }
    }

    @Test
    public void methodLevelOverridesClassLevel() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new Sample());

        assertEquals(CommandType.VALUE, registry.typeOf("t_1").orElseThrow());
        assertEquals("未标注的方法继承类级", CommandType.VALUE, registry.typeOf("t_2").orElseThrow());
        assertEquals("方法级覆盖类级", CommandType.READ, registry.typeOf("t_3").orElseThrow());
        assertTrue("非指令方法不入表", registry.typeOf("notACommand").isEmpty());
    }

    @Test
    public void classLevelFeaturesApplyToInheritedMethods() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new Sample());
        assertEquals(Set.of(Feature.TRADE),
                registry.classificationOf("t_2").orElseThrow().features());
    }

    @Test
    public void unclassifiedListenerRegistersNothing() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new Unclassified());
        assertEquals(0, registry.size());
    }

    @Test
    public void keepsTags() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new Sample());
        assertArrayEquals(new String[]{"trade", "market"}, registry.tagsOf("t_1"));
        assertArrayEquals(new String[0], registry.tagsOf("t_3"));
    }

    @Test
    public void ignoresNull() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(null);
        assertEquals(0, registry.size());
    }

    @Test
    public void realListenersAreClassifiable() {
        RiskCommandRegistry registry = new RiskCommandRegistry();
        registry.register(new UserCommandListeners(null));
        registry.register(new com.zyd.game.gameserver.user.mail.MailListeners(null));
        registry.register(new com.zyd.game.gameserver.module.activity.ConfigHandshakeListeners(null));
        assertEquals(CommandType.SESSION, registry.typeOf("0_1").orElseThrow());
        assertEquals(CommandType.GAMEPLAY, registry.typeOf("0_3").orElseThrow());
        assertEquals(CommandType.VALUE, registry.typeOf("90_2_2").orElseThrow());
        assertEquals(CommandType.READ, registry.typeOf("90_2_0").orElseThrow());
    }
}
