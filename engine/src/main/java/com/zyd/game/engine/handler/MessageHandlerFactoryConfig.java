package com.zyd.game.engine.handler;

import java.util.Arrays;
import java.util.List;
import com.zyd.game.engine.api.handler.MessageHandler;
import com.zyd.game.engine.config.EngineConfigYaml;

/**
 * 消息处理器工厂配置：把 YAML 的 {@code messageHandlerFactory} 段落转成"按类型字节索引的处理器表"。
 *
 * <p>
 * <b>为什么这个类在 {@code handler} 而不是 {@code config}</b>：它描述的是<b>处理器</b>——
 * 字段类型是 {@link MessageHandler} 与 {@link EMessageHandler}，内容也是"每种类型用哪个类、
 * 载荷走不走 protobuf"。2026-10-10 之前它在 {@code config}，于是 {@code config} 反向依赖
 * {@code handler}，与"处理器工厂读配置"（{@code handler -> config}）构成包级双向依赖。
 *
 * <p>
 * <b>表由代码决定，配置只覆盖"载荷格式"（2026-10-13 定稿）</b>：
 * <ul>
 * <li><b>哪些 type、各用哪个类</b> → 代码里的 {@link EMessageHandler} 枚举。加一族就是
 * "写一个处理器类 + 加一行枚举"，两者本来就在同一次改动里，<b>不需要</b>再开一个配置面；</li>
 * <li><b>每个 type 的载荷是不是 protobuf</b> → YAML 的 {@code requestMsgInputType}。
 * 这个是真需要的：压测端把 PING_PONG 改成 JSON 输入（见 windowbench 的基准工具）。</li>
 * </ul>
 * <b>为什么不做"按类名配置处理器"</b>：那是"理论上能换实现"的旋钮，实际没人换；
 * 代价却是实的 —— 覆盖内置 type 1/2/4 之后，运行时的强转
 * （{@code getAdminMessageHandler()} / {@code getCmdPbWithSeqMessageHandler()}）会在取处理器时炸，
 * 而配置面看起来完全正常。<b>配置越少越好：一个没人拧的旋钮就是负债。</b>
 *
 *
 * <p>
 * <b>并发约定</b>：本类是不可变值对象，构建完成后可安全并发读。
 */
public class MessageHandlerFactoryConfig {

    private static final int PROTO_MSG_INPUT_TYPE = 0;

    /** 按消息类型字节索引；下标处为 {@code null} 表示该类型没有处理器。 */
    public final MessageHandlerInfo[] messageHandlerInfos;

    /**
     * 从 YAML 配置构建。
     *
     * @param yamlConfig YAML 里的 {@code messageHandlerFactory} 段落，可为 {@code null}
     *                   （表示"没配"，此时每种处理器都用默认输入类型）
     */
    public static MessageHandlerFactoryConfig fromYaml(EngineConfigYaml.MessageHandlerFactoryConfigYaml yamlConfig) {
        List<EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem> items =
                yamlConfig == null ? null : yamlConfig.getHandlers();
        return new MessageHandlerFactoryConfig(items);
    }

    MessageHandlerFactoryConfig(List<EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem> handlerItems) {
        int maxType = -1;
        for (EMessageHandler handler : EMessageHandler.values()) {
            if (handler.type > maxType) {
                maxType = handler.type;
            }
        }
        MessageHandlerInfo[] infos = new MessageHandlerInfo[maxType + 1];
        Arrays.fill(infos, null);
        for (EMessageHandler handler : EMessageHandler.values()) {
            int type = handler.type;
            infos[type] = new MessageHandlerInfo(handler.clazz, getRequestMsgInputType(type, handlerItems));
        }
        this.messageHandlerInfos = infos;
    }

    private static int getRequestMsgInputType(int handlerType,
            List<EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem> items) {
        if (items == null) {
            return PROTO_MSG_INPUT_TYPE;
        }
        for (EngineConfigYaml.MessageHandlerFactoryConfigYaml.HandlerItem item : items) {
            if (item.getType() == handlerType) {
                return item.getRequestMsgInputType();
            }
        }
        return PROTO_MSG_INPUT_TYPE;
    }

    /** 单个处理器的构造信息。 */
    public static class MessageHandlerInfo {
        public final Class<? extends MessageHandler> clazz;
        private final int requestMsgInputType;

        public MessageHandlerInfo(Class<? extends MessageHandler> clazz, int requestMsgInputType) {
            this.clazz = clazz;
            this.requestMsgInputType = requestMsgInputType;
        }

        /** 载荷是否是 protobuf（否则按 JSON 输入处理）。 */
        public boolean isProtoMsgInput() {
            return requestMsgInputType == PROTO_MSG_INPUT_TYPE;
        }
    }
}
