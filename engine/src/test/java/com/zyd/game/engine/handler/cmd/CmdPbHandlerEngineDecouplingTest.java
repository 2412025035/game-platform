package com.zyd.game.engine.handler.cmd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.junit.Test;

import com.zyd.game.engine.GameServerEngine;
import com.zyd.game.engine.api.ServerContext;
import com.zyd.game.engine.api.extension.request.CmdRequestType;
import com.zyd.game.engine.api.session.SessionIdentifier;
import com.zyd.game.engine.config.SystemPropertyKeys;
import com.zyd.game.engine.extension.request.CmdRequestDispatcher;
import com.zyd.game.engine.handler.ProtoResourceLoadState;

/**
 * CmdPb 处理器与引擎解耦的结构守卫（backlog 15 第五片，2026-12-11）。
 *
 * <h2>为什么这三条断言必须有用例</h2>
 * 这次改造把基类的 {@code GameServerEngine} 字段换成了一个「关非法会话」动作，
 * 于是有两种退化是编译期<b>发现不了</b>的：
 * <ul>
 *   <li>某个子类又把引擎字段加回来 —— 编译通过，但构造处理器又变成「必须起引擎」；</li>
 *   <li>为了解耦顺手把 {@code (byte, boolean, GameServerEngine)} 反射入口改掉 ——
 *       {@code MessageHandlerFactory} 按这个三元组精确查找构造器，改形参类型不会编译报错，
 *       只在启动期表现为「找不到构造器」，而那正是这段注释一直在防的事。</li>
 * </ul>
 * 第三条（窄构造器能真的构造出实例）把「解耦」从口号变成可执行事实：没有引擎、
 * 只有一个 {@code ServerContext} 代理，处理器照样构造成功，且注入的动作确实被接到了字段上。
 *
 * <p>用例不起引擎、不起线程、不 sleep，全部是纯结构与纯构造断言。
 */
public class CmdPbHandlerEngineDecouplingTest {

    @Test
    public void reflectionEntryKeepsEngineSignature() throws Exception {
        Constructor<CmdPbWithSeqMessageHandler> withSeq = CmdPbWithSeqMessageHandler.class
                .getDeclaredConstructor(byte.class, boolean.class, GameServerEngine.class);
        assertEquals(3, withSeq.getParameterCount());

        Constructor<CmdPbWithoutSeqMessageHandler> withoutSeq = CmdPbWithoutSeqMessageHandler.class
                .getDeclaredConstructor(byte.class, boolean.class, GameServerEngine.class);
        assertEquals(3, withoutSeq.getParameterCount());
    }

    @Test
    public void handlersDoNotRetainEngineField() {
        Class<?>[] handlers = { CmdPbMessageHandler.class, CmdPbWithSeqMessageHandler.class,
                CmdPbWithoutSeqMessageHandler.class };
        for (Class<?> handler : handlers) {
            for (Class<?> k = handler; k != null && k != Object.class; k = k.getSuperclass()) {
                for (Field field : k.getDeclaredFields()) {
                    assertFalse(handler.getSimpleName() + " 仍持有引擎字段: " + field,
                            field.getType() == GameServerEngine.class);
                }
            }
        }
    }

    @Test
    public void narrowConstructorBuildsHandlersWithoutEngine() throws Exception {
        Path protoDir = Files.createTempDirectory("cmd-pb-narrow-ctor");
        String oldDescSet = System.getProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH);
        String oldMapping = System.getProperty(SystemPropertyKeys.PROTO_MAPPING_PATH);
        try {
            System.setProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, protoDir.toString());
            System.setProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, protoDir.toString());

            ServerContext server = fakeServerContext();
            List<SessionIdentifier> closed = new ArrayList<SessionIdentifier>();
            Consumer<SessionIdentifier> closer = closed::add;

            CmdPbWithSeqMessageHandler withSeq = new CmdPbWithSeqMessageHandler((byte) 0x12, true, server,
                    new CmdRequestDispatcher(CmdRequestType.PROTOBUF), new ProtoResourceLoadState(), closer);
            CmdPbWithoutSeqMessageHandler withoutSeq = new CmdPbWithoutSeqMessageHandler((byte) 0x13, true, server,
                    new CmdRequestDispatcher(CmdRequestType.PROTOBUF), new ProtoResourceLoadState(), closer);

            assertNotNull(withSeq);
            assertNotNull(withoutSeq);

            Field closerField = CmdPbMessageHandler.class.getDeclaredField("closeIllegalSession");
            closerField.setAccessible(true);
            @SuppressWarnings("unchecked")
            Consumer<SessionIdentifier> wired = (Consumer<SessionIdentifier>) closerField.get(withSeq);
            wired.accept(fakeSessionIdentifier());
            assertEquals(1, closed.size());
        } finally {
            restoreProperty(SystemPropertyKeys.PROTO_DESCRIPTOR_SET_PATH, oldDescSet);
            restoreProperty(SystemPropertyKeys.PROTO_MAPPING_PATH, oldMapping);
            deleteQuietly(protoDir);
        }
    }

    private static ServerContext fakeServerContext() {
        return (ServerContext) Proxy.newProxyInstance(ServerContext.class.getClassLoader(),
                new Class<?>[] { ServerContext.class }, (proxy, method, args) -> {
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) {
                        return Boolean.FALSE;
                    }
                    if (type == int.class) {
                        return 0;
                    }
                    if (type == long.class) {
                        return 0L;
                    }
                    return null;
                });
    }

    private static SessionIdentifier fakeSessionIdentifier() {
        return (SessionIdentifier) Proxy.newProxyInstance(SessionIdentifier.class.getClassLoader(),
                new Class<?>[] { SessionIdentifier.class }, (proxy, method, args) -> null);
    }

    private static void restoreProperty(String key, String oldValue) {
        if (oldValue == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, oldValue);
        }
    }

    private static void deleteQuietly(Path dir) {
        try {
            Files.deleteIfExists(dir);
        } catch (Exception ignored) {
        }
    }
}