package com.zyd.game.engine.client.admin.websocket;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.client.SimpleWebSocketClient;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

public class WebSocketAdmin {

    public static void main(String[] args) throws Exception {
        // 我把参数布局固定成 url user password cmd [args...]（注意第一个是 url 而不是 ip+port）——
        // 与 TcpBinaryAdmin 的差异只在这一项，改协议参数时两边要一起看。
        String url = args[0];
        String user = args[1];
        String password = args[2];
        String cmd = args[3];
        String[] cmdArgs = new String[args.length - 4];
        System.arraycopy(args, 4, cmdArgs, 0, cmdArgs.length);
        System.out.printf("user=%s password=%s\n", user, "******");
        System.out.printf("cmd=%s args=%s\n", cmd, Arrays.toString(cmdArgs));

        CountDownLatch latch = new CountDownLatch(1);

        Consumer<MyByteBuffer> onReceive = (input) -> {
            int resultCode = input.getInt();
            String resultDescription = input.getPrefixedString(4);
            System.out.printf("resultCode=%d\n", resultCode);
            System.out.printf("resultDescription=%s\n", resultDescription);
            latch.countDown();
        };

        // 用 try-with-resources 包住客户端：异常路径也要关连接。
        // 我不手写 finally，是因为漏关一次就会占住服务端一个会话位（admin 通道的会话数是有限的）。
        try (SimpleWebSocketClient client = new SimpleWebSocketClient(url, onReceive)) {
            // 连不上是最常见的用法错误（url 写错、服务端没起），所以我单独捕获并给一句可读的日志，
            // 而不是让它冒到最外层变成一串堆栈。
            try {
                client.connect();
            } catch (Exception e) {
                EngineLogger.defaultLog.error("Can't connect to web socket server: " + url, e);
                return;
            }
            // 上行只有一句：请求体的字段拼装全在 SimpleWebSocketClient#write4Admin 里，
            // 我刻意不在这里再拼一遍 —— 两份拼装代码迟早会漂移，而这是字节契约。
            client.write4Admin((byte) 1, user,
                    password, cmd, cmdArgs);
            latch.await();
        } catch (InterruptedException ie) {
            // 我吞掉中断是刻意的：这里的中断只可能来自"不想再等响应"，
            // 而 latch 要么已在 onReceive 里 countDown，要么根本不会再来；
            // 重新抛出只会让 main 抛一个与用户意图无关的异常。
        } catch (Exception e) {
            e.printStackTrace(System.err);
        }
    }
}
