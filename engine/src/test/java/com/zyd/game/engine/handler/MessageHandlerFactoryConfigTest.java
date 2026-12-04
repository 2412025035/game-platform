package com.zyd.game.engine.handler;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Collections;

import org.junit.Test;

import com.zyd.game.engine.config.EngineConfigYaml.MessageHandlerFactoryConfigYaml;
import com.zyd.game.engine.config.EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem;
import com.zyd.game.engine.handler.admin.AdminMessageHandler;
import com.zyd.game.engine.handler.pingpong.PingPongMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithSeqMessageHandler;
import com.zyd.game.engine.handler.cmd.CmdPbWithoutSeqMessageHandler;

/**
 * 守住处理器表的形状：<b>表由代码决定，配置只能覆盖"载荷格式"</b>。
 *
 * <p>
 * <b>为什么需要它（2026-10-13 定稿）</b>：这条用例一开始是"配了 {@code clazz} 必须真的换处理器"，
 * 后来<b>反向</b>了 —— 按"配置越少越好"的判断，"按类名换处理器"是个没人拧的旋钮，
 * 却带来真实代价（覆盖内置 type 1/2/4 后运行时的强转会炸，而配置面看起来正常）。
 * 现在它守的是：
 * <ul>
 * <li>不配 → 4 个内置处理器 + 全部按 protobuf；</li>
 * <li>配了 {@code requestMsgInputType} → 只有载荷格式变（这是 windowbench 真在用的）；
 * <li>配了 {@code clazz} → <b>不生效</b>（处理器仍是内置表里的那个），并且会打 WARN
 * （"配了不生效必须可见"）。</li>
 * </ul>
 *
 * <p>
 * <b>并发约定</b>：JUnit 默认单线程；本类只构建配置对象，不起引擎、不读盘。
 */
public class MessageHandlerFactoryConfigTest {

    private static final int TYPE_ADMIN = EMessageHandler.ADMIN.type;
    private static final int TYPE_CMD_PB_WITHOUT_SEQ = EMessageHandler.CMD_PB_WITHOUT_SEQ.type;
    private static final int TYPE_PING_PONG = EMessageHandler.PING_PONG.type;
    private static final int TYPE_CMD_PB_WITH_SEQ = EMessageHandler.CMD_PB_WITH_SEQ.type;

    /** 不配 → 4 个内置处理器，载荷都按 protobuf。 */
    @Test
    public void unconfiguredUsesBuiltInTable() {
        assertBuiltInTable(MessageHandlerFactoryConfig.fromYaml(null));
        assertBuiltInTable(MessageHandlerFactoryConfig.fromYaml(new MessageHandlerFactoryConfigYaml()));
        MessageHandlerFactoryConfigYaml empty = new MessageHandlerFactoryConfigYaml();
        empty.setHandlers(new ArrayList<HandlerItem>());
        assertBuiltInTable(MessageHandlerFactoryConfig.fromYaml(empty));
    }

    /** 配置只改载荷格式：处理器类不变，未列出的 type 仍按 protobuf。 */
    @Test
    public void configuredInputTypeOverridesOnlyThePayloadFormat() {
        MessageHandlerFactoryConfig config =
                MessageHandlerFactoryConfig.fromYaml(wrap(item(TYPE_PING_PONG, null, 1)));

        assertSame("处理器类不受配置影响", PingPongMessageHandler.class,
                config.messageHandlerInfos[TYPE_PING_PONG].clazz);
        assertFalse("requestMsgInputType=1 → 按 JSON 解析",
                config.messageHandlerInfos[TYPE_PING_PONG].isProtoMsgInput());
        assertTrue("没列出的 type 仍按 protobuf",
                config.messageHandlerInfos[TYPE_ADMIN].isProtoMsgInput());
    }

    /**
     * 配了 {@code clazz} → <b>被忽略</b>（处理器仍是内置表里的那个）。
     * <p>
     * 这条断言是"有意为之"的：它把"这个键不生效"变成构建期能看见的事实，
     * 免得有人以为改配置能换处理器（旧模板正是这么误导的）。运行时会打 WARN。
     */
    @Test
    public void configuredClazzIsIgnored() {
        MessageHandlerFactoryConfig config = MessageHandlerFactoryConfig.fromYaml(
                wrap(item(TYPE_PING_PONG, AdminMessageHandler.class.getName(), 0)));

        assertSame("clazz 不生效：仍是内置表里的 PingPongMessageHandler",
                PingPongMessageHandler.class, config.messageHandlerInfos[TYPE_PING_PONG].clazz);
    }

    /** 表只覆盖内置枚举的 type：下标 0 空着，长度 = 最大 type + 1。 */
    @Test
    public void tableCoversExactlyTheBuiltInTypes() {
        MessageHandlerFactoryConfig config = MessageHandlerFactoryConfig.fromYaml(null);

        assertEquals("最大 type 是 4 → 数组长度 5（下标 0 没有处理器）",
                EMessageHandler.CMD_PB_WITH_SEQ.type + 1, config.messageHandlerInfos.length);
        assertNull("type 0 没有内置处理器", config.messageHandlerInfos[0]);
        assertSame(AdminMessageHandler.class, config.messageHandlerInfos[TYPE_ADMIN].clazz);
        assertSame(CmdPbWithoutSeqMessageHandler.class, config.messageHandlerInfos[TYPE_CMD_PB_WITHOUT_SEQ].clazz);
        assertSame(CmdPbWithSeqMessageHandler.class, config.messageHandlerInfos[TYPE_CMD_PB_WITH_SEQ].clazz);
    }

    /** 配了未知的 type 不会"追加一族"：表仍只覆盖内置 type（判据同 {@link #configuredClazzIsIgnored}）。 */
    @Test
    public void configuredUnknownTypeDoesNotExtendTheTable() {
        MessageHandlerFactoryConfig config =
                MessageHandlerFactoryConfig.fromYaml(wrap(item(5, null, 0)));

        assertEquals("表长度仍由内置枚举决定", EMessageHandler.CMD_PB_WITH_SEQ.type + 1,
                config.messageHandlerInfos.length);
    }

    private static void assertBuiltInTable(MessageHandlerFactoryConfig config) {
        MessageHandlerFactoryConfig.MessageHandlerInfo[] infos = config.messageHandlerInfos;
        assertEquals("内置表覆盖 0..4（下标 0 空着）", 5, infos.length);
        assertNull("type 0 没有内置处理器", infos[0]);
        assertSame(AdminMessageHandler.class, infos[TYPE_ADMIN].clazz);
        assertSame(CmdPbWithoutSeqMessageHandler.class, infos[TYPE_CMD_PB_WITHOUT_SEQ].clazz);
        assertSame(PingPongMessageHandler.class, infos[TYPE_PING_PONG].clazz);
        assertSame(CmdPbWithSeqMessageHandler.class, infos[TYPE_CMD_PB_WITH_SEQ].clazz);
        for (int type = 0; type < infos.length; type++) {
            if (infos[type] != null) {
                assertTrue("未配置 requestMsgInputType 时按 protobuf 解析（type=" + type + "）",
                        infos[type].isProtoMsgInput());
            }
        }
    }

    private static HandlerItem item(int type, String clazz, int requestMsgInputType) {
        HandlerItem item = new HandlerItem();
        item.setType(type);
        item.setClazz(clazz);
        item.setRequestMsgInputType(requestMsgInputType);
        return item;
    }

    private static MessageHandlerFactoryConfigYaml wrap(HandlerItem item) {
        MessageHandlerFactoryConfigYaml yaml = new MessageHandlerFactoryConfigYaml();
        yaml.setHandlers(Collections.singletonList(item));
        return yaml;
    }
}
