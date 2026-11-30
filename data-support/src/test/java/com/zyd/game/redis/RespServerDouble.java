package com.zyd.game.redis;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>极简 RESP 服务端替身</b>：让 Redis 客户端的往返用例在没有真 Redis 的机器上也能跑。
 *
 * <p><b>为什么需要它</b>：jedis 2.7.2 → 5.x 是一次真实的客户端重写
 * （{@code ShardedJedis} 被删除、改成 {@code JedisPool} + {@code DefaultJedisClientConfig}）。
 * 这类改动的三处错误<b>编译期看不出来</b>：{@code MSET} 的键值拼接顺序、
 * {@code incr} / {@code expire} 的返回语义、以及「连接超时 / 读超时是否真的生效」。
 * 而本机常常没有 Redis（{@code 127.0.0.1:6379} 不一定在跑），
 * 于是这些断言只会被 {@code Assume} 跳过 —— <b>跳过在报告里看着和通过差不多</b>。
 *
 * <p><b>它支持什么</b>（只覆盖本工程实际用到的命令）：{@code PING} / {@code GET} / {@code SET} /
 * {@code DEL} / {@code INCR} / {@code EXPIRE} / {@code MSET} / {@code QUIT}。
 * 其余命令回 {@code -ERR unknown command}；{@code CLIENT SETINFO} 这类客户端元数据命令
 * 同样回错误，jedis 会忽略它（这是 jedis 自己的容错行为，不是本替身放宽了标准）。
 *
 * <p><b>它不证明什么</b>：不证明 Redis 的真实行为（过期、持久化、集群、主从全都没有实现），
 * 也不证明性能。它只证明「客户端把命令发对了、把回包解析对了、超时设置生效」。
 * 因此真 Redis 用例（{@code -Dplatform.redis.endpoint}）仍然保留：两者互补，不互相替代。
 *
 * <p><b>并发</b>：每个连接一个虚拟线程；键值表是 {@link ConcurrentHashMap}。
 */
final class RespServerDouble implements AutoCloseable {

    private final ServerSocket serverSocket;
    private final Map<String, String> store = new ConcurrentHashMap<>();
    private final List<Socket> clients = new CopyOnWriteArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final AtomicLong servedCommands = new AtomicLong();
    private final String name;

    private RespServerDouble(ServerSocket serverSocket, String name) {
        this.serverSocket = serverSocket;
        this.name = name;
    }

    /** 在回环地址上随机取一个空闲端口启动。 */
    static RespServerDouble start() {
        try {
            ServerSocket socket = new ServerSocket(0, 16, InetAddress.getLoopbackAddress());
            RespServerDouble server = new RespServerDouble(socket, "resp-double-" + socket.getLocalPort());
            server.acceptLoop();
            return server;
        } catch (IOException e) {
            throw new UncheckedIOException("启动 RESP 替身失败", e);
        }
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    /** 已处理的命令条数（用例据此断言「命令真的到了服务端」）。 */
    long servedCommands() {
        return servedCommands.get();
    }

    /** 当前键值表快照（只读，用于断言 MSET 的落点）。 */
    Map<String, String> snapshot() {
        return Map.copyOf(store);
    }

    private void acceptLoop() {
        Thread thread = new Thread(() -> {
            while (running.get()) {
                try {
                    Socket client = serverSocket.accept();
                    clients.add(client);
                    Thread handler = new Thread(() -> handle(client), name + "-conn");
                    handler.setDaemon(true);
                    handler.start();
                } catch (IOException e) {
                    // 关闭时的 accept 异常是正常退出路径
                    return;
                }
            }
        }, name + "-accept");
        thread.setDaemon(true);
        thread.start();
    }

    private void handle(Socket client) {
        try (Socket socket = client;
             InputStream in = new BufferedInputStream(socket.getInputStream());
             OutputStream out = socket.getOutputStream()) {
            while (running.get()) {
                List<String> command = readCommand(in);
                if (command == null) {
                    return;
                }
                servedCommands.incrementAndGet();
                writeReply(out, execute(command));
            }
        } catch (IOException e) {
            // 连接断开是正常路径
        }
    }

    /** 只解析 RESP 数组（客户端发的就是这个形态）：{@code *N\r\n$len\r\n<bytes>\r\n…}。 */
    private static List<String> readCommand(InputStream in) throws IOException {
        String header = readLine(in);
        if (header == null || header.isEmpty()) {
            return null;
        }
        if (!header.startsWith("*")) {
            // 内联命令（telnet 风格）：按空格切，方便人工连上来试
            return new ArrayList<>(List.of(header.trim().split("\\s+")));
        }
        int count = Integer.parseInt(header.substring(1));
        List<String> parts = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String lengthLine = readLine(in);
            if (lengthLine == null) {
                return null;
            }
            int length = Integer.parseInt(lengthLine.substring(1));
            byte[] payload = in.readNBytes(length);
            readLine(in); // 结尾的 CRLF
            parts.add(new String(payload, StandardCharsets.UTF_8));
        }
        return parts;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder(16);
        int current;
        while ((current = in.read()) != -1) {
            if (current == '\r') {
                int next = in.read();
                if (next == '\n') {
                    return sb.toString();
                }
                sb.append((char) current).append((char) next);
                continue;
            }
            sb.append((char) current);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    private String execute(List<String> command) {
        if (command.isEmpty()) {
            return "-ERR empty command\r\n";
        }
        String verb = command.get(0).toUpperCase(java.util.Locale.ROOT);
        switch (verb) {
            case "PING":
                return "+PONG\r\n";
            case "QUIT":
                return "+OK\r\n";
            case "GET": {
                String value = store.get(command.get(1));
                return value == null ? "$-1\r\n" : bulk(value);
            }
            case "SET":
                store.put(command.get(1), command.get(2));
                return "+OK\r\n";
            case "DEL": {
                long removed = 0;
                for (int i = 1; i < command.size(); i++) {
                    if (store.remove(command.get(i)) != null) {
                        removed++;
                    }
                }
                return ":" + removed + "\r\n";
            }
            case "INCR": {
                String key = command.get(1);
                String current = store.get(key);
                long value;
                try {
                    value = current == null ? 0L : Long.parseLong(current);
                } catch (NumberFormatException e) {
                    return "-ERR value is not an integer or out of range\r\n";
                }
                value++;
                store.put(key, Long.toString(value));
                return ":" + value + "\r\n";
            }
            case "EXPIRE":
                // 不实现真实过期：只回答「键存在就是 1，不存在就是 0」，与 Redis 对已存在键的语义一致
                return (store.containsKey(command.get(1)) ? ":1\r\n" : ":0\r\n");
            case "MSET": {
                if (command.size() < 3 || (command.size() - 1) % 2 != 0) {
                    return "-ERR wrong number of arguments for 'mset' command\r\n";
                }
                for (int i = 1; i + 1 < command.size(); i += 2) {
                    store.put(command.get(i), command.get(i + 1));
                }
                return "+OK\r\n";
            }
            default:
                return "-ERR unknown command '" + verb + "'\r\n";
        }
    }

    private static String bulk(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        return "$" + bytes.length + "\r\n" + value + "\r\n";
    }

    private static void writeReply(OutputStream out, String reply) throws IOException {
        out.write(reply.getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Override
    public void close() {
        running.set(false);
        for (Socket client : clients) {
            try {
                client.close();
            } catch (IOException ignored) {
                // 关闭替身时的连接异常不影响用例结论
            }
        }
        try {
            serverSocket.close();
        } catch (IOException ignored) {
            // 同上
        }
    }
}
