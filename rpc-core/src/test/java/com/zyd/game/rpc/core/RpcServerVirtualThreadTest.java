package com.zyd.game.rpc.core;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

import org.junit.After;
import org.junit.Test;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;

import io.grpc.MethodDescriptor;
import io.grpc.ServerServiceDefinition;
import io.grpc.StatusRuntimeException;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;

/**
 * <b>线程模型与传输底座</b>：
 * <ul>
 *   <li>gRPC 服务端处理器运行在虚拟线程上（阻塞等待不占平台线程）；</li>
 *   <li>并发阻塞冒烟：并发 RPC 在处理器里同步等待后全部完成；</li>
 *   <li>{@link RpcChannel#call} 在平台线程上被 {@link BlockingGuard} 抓到；</li>
 *   <li>{@link RpcChannel#callAsync} 在平台线程调用不阻塞、结果经 future 返回。</li>
 * </ul>
 */
public class RpcServerVirtualThreadTest {

    private static final Descriptor ECHO = echoDescriptor();
    private static final MethodDescriptor<DynamicMessage, DynamicMessage> METHOD =
            RpcMethods.unary("test.EchoService", "Echo", ECHO, ECHO);

    private final List<Boolean> handlerVirtual = new CopyOnWriteArrayList<>();
    private RpcServer server;
    private RpcChannel channel;

    @After
    public void tearDown() {
        BlockingGuard.reset();
        if (channel != null) {
            channel.close();
        }
        if (server != null) {
            server.close();
        }
    }

    private void start(long handlerSleepMs) {
        ServerServiceDefinition service = ServerServiceDefinition.builder("test.EchoService")
                .addMethod(METHOD, ServerCalls.asyncUnaryCall(
                        new ServerCalls.UnaryMethod<DynamicMessage, DynamicMessage>() {
                            @Override
                            public void invoke(DynamicMessage request, StreamObserver<DynamicMessage> observer) {
                                handlerVirtual.add(Thread.currentThread().isVirtual());
                                if (handlerSleepMs > 0) {
                                    try {
                                        Thread.sleep(handlerSleepMs);
                                    } catch (InterruptedException e) {
                                        Thread.currentThread().interrupt();
                                    }
                                }
                                observer.onNext(request);
                                observer.onCompleted();
                            }
                        }))
                .build();
        server = RpcServer.start(0, service);
        channel = RpcChannel.connect("127.0.0.1", server.port(), 5_000L);
    }

    private static DynamicMessage echo(String text) {
        return DynamicMessage.newBuilder(ECHO)
                .setField(ECHO.findFieldByName("text"), text)
                .build();
    }

    @Test
    public void handlerRunsOnVirtualThread() throws Exception {
        start(0);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            DynamicMessage reply = pool.submit(() -> channel.call(METHOD, echo("hi"))).get(5, TimeUnit.SECONDS);
            assertEquals("hi", reply.getField(ECHO.findFieldByName("text")));
        }
        assertEquals(1, handlerVirtual.size());
        assertTrue("gRPC handler 必须跑在虚拟线程上", handlerVirtual.get(0));
    }

    @Test
    public void concurrentBlockingHandlersDoNotExhaustCarriers() throws Exception {
        start(100);
        int calls = 24;
        CountDownLatch done = new CountDownLatch(calls);
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        long startNanos = System.nanoTime();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < calls; i++) {
                String text = "m" + i;
                pool.execute(() -> {
                    try {
                        DynamicMessage reply = channel.call(METHOD, echo(text));
                        if (!text.equals(reply.getField(ECHO.findFieldByName("text")))) {
                            failures.add(new AssertionError("应答内容不一致: " + text));
                        }
                    } catch (Throwable t) {
                        failures.add(t);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue("并发阻塞 RPC 未在预期时间内完成", done.await(10, TimeUnit.SECONDS));
        }
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue("并发失败: " + failures, failures.isEmpty());
        assertTrue("全部 handler 都应运行在虚拟线程", handlerVirtual.stream().allMatch(Boolean::booleanValue));
        assertTrue("并发阻塞不应串行化到超时: " + elapsedMs + "ms", elapsedMs < 8_000L);
    }

    @Test
    public void inFlightBudgetSuspendsVirtualThreadsUntilDownstreamCompletes() throws Exception {
        start(600);
        channel.close();
        channel = RpcChannel.connect("127.0.0.1", server.port(), 5_000L, 1);
        AtomicInteger completed = new AtomicInteger();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<DynamicMessage> first = pool.submit(() -> channel.call(METHOD, echo("first")));
            while (handlerVirtual.isEmpty()) {
                Thread.sleep(5);
            }
            Future<DynamicMessage> second = pool.submit(() -> {
                DynamicMessage reply = channel.call(METHOD, echo("second"));
                completed.incrementAndGet();
                return reply;
            });
            Thread.sleep(80);
            assertFalse("许可耗尽时第二个虚拟线程应挂起等待许可", second.isDone());
            assertEquals("first", first.get(5, TimeUnit.SECONDS).getField(ECHO.findFieldByName("text")));
            assertEquals("second", second.get(5, TimeUnit.SECONDS).getField(ECHO.findFieldByName("text")));
        }
        assertEquals(1, completed.get());
        assertTrue(handlerVirtual.stream().allMatch(Boolean::booleanValue));
    }

    @Test
    public void concurrentBlockingCallsDoNotPinVirtualThreadCarriers() throws Exception {
        start(80);
        int calls = 24;
        Path dump = Files.createTempFile("vthread-pinned-", ".jfr");
        List<Throwable> failures = new CopyOnWriteArrayList<>();
        try {
            try (Recording recording = new Recording()) {
                recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ZERO);
                recording.start();
                try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
                    CountDownLatch done = new CountDownLatch(calls);
                    for (int i = 0; i < calls; i++) {
                        String text = "pin-" + i;
                        pool.execute(() -> {
                            try {
                                channel.call(METHOD, echo(text));
                            } catch (Throwable t) {
                                failures.add(t);
                            } finally {
                                done.countDown();
                            }
                        });
                    }
                    assertTrue("并发 RPC 未在预期时间内完成", done.await(10, TimeUnit.SECONDS));
                }
                recording.stop();
                recording.dump(dump);
            }
            assertTrue("并发失败: " + failures, failures.isEmpty());
            assertTrue("handler 应运行在虚拟线程", handlerVirtual.stream().allMatch(Boolean::booleanValue));
            List<RecordedEvent> pinned = RecordingFile.readAllEvents(dump).stream()
                    .filter(event -> event.getEventType().getName().equals("jdk.VirtualThreadPinned"))
                    .filter(event -> event.getThread() != null
                            && event.getThread().getJavaName().startsWith("grpc-server-"))
                    .toList();
            assertTrue("gRPC 处理线程出现载体钉住事件: " + pinned, pinned.isEmpty());
        } finally {
            Files.deleteIfExists(dump);
        }
    }

    @Test
    public void blockingGuardCatchesSyncCallOnPlatformThread() {
        start(0);
        List<String> violations = new CopyOnWriteArrayList<>();
        BlockingGuard.setHandler((where, thread) -> violations.add(where + "@" + thread.getName()));
        assertNotNull(channel.call(METHOD, echo("platform")));
        assertEquals(1, violations.size());
        assertTrue(violations.get(0).contains("test.EchoService/Echo"));
        BlockingGuard.setHandler((where, thread) -> {
            throw new AssertionError("平台线程阻塞: " + where);
        });
        assertThrows(AssertionError.class, () -> channel.call(METHOD, echo("platform")));
    }

    @Test
    public void blockingGuardAllowsSyncCallOnVirtualThread() throws Exception {
        start(0);
        AtomicBoolean flagged = new AtomicBoolean();
        BlockingGuard.setHandler((where, thread) -> flagged.set(true));
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            DynamicMessage reply = pool.submit(() -> channel.call(METHOD, echo("virtual"))).get(5, TimeUnit.SECONDS);
            assertEquals("virtual", reply.getField(ECHO.findFieldByName("text")));
        }
        assertTrue("虚拟线程同步调用不应被拦截", !flagged.get());
    }

    @Test
    public void callAsyncDoesNotBlockPlatformThreadAndPropagatesFailure() throws Exception {
        start(200);
        long startNanos = System.nanoTime();
        java.util.concurrent.CompletableFuture<DynamicMessage> future = channel.callAsync(METHOD, echo("async"));
        long submitMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
        assertTrue("callAsync 必须立即返回: " + submitMs + "ms", submitMs < 150L);
        DynamicMessage reply = future.get(5, TimeUnit.SECONDS);
        assertEquals("async", reply.getField(ECHO.findFieldByName("text")));

        // 失败也兑现到 future（方法名不存在 -> UNIMPLEMENTED），而不是抛到调用线程。
        MethodDescriptor<DynamicMessage, DynamicMessage> unknown = RpcMethods.unary(
                "test.EchoService", "NoSuchMethod", ECHO, ECHO);
        assertThrows(Exception.class, () -> channel.callAsync(unknown, echo("x")).get(5, TimeUnit.SECONDS));
        try {
            channel.callAsync(unknown, echo("x")).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            Throwable cause = e.getCause();
            assertTrue("应保留 gRPC 状态异常: " + cause, cause instanceof StatusRuntimeException);
        }
    }

    private static Descriptor echoDescriptor() {
        FileDescriptorProto proto = FileDescriptorProto.newBuilder()
                .setName("echo_test.proto")
                .setPackage("test")
                .setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder()
                        .setName("Echo")
                        .addField(FieldDescriptorProto.newBuilder()
                                .setName("text")
                                .setNumber(1)
                                .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                                .setType(FieldDescriptorProto.Type.TYPE_STRING)
                                .setJsonName("text")))
                .build();
        try {
            FileDescriptor file = FileDescriptor.buildFrom(proto, new FileDescriptor[0]);
            return file.findMessageTypeByName("Echo");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
