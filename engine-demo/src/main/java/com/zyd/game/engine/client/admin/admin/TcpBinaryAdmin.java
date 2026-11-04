package com.zyd.game.engine.client.admin.admin;

import com.zyd.game.engine.api.buffer.MyByteBuffer;
import com.zyd.game.engine.client.SimpleTcpBinaryClient;

import java.io.IOException;
import java.util.Arrays;

public class TcpBinaryAdmin {

    public static void main(String[] args) {
        // 我把参数布局固定成 "ip port user password cmd [args...]"：这是 admin 通道的
        // 请求体形状决定的（见下面"上行"段的字段顺序），改一处就必须两处一起改。
        String ip = args[0];
        int port = Integer.parseInt(args[1]);
        String user = args[2];
        String password = args[3];
        String cmd = args[4];
        String[] cmdArgs = new String[args.length - 5];
        System.arraycopy(args, 5, cmdArgs, 0, cmdArgs.length);
        System.out.printf("user=%s password=%s\n", user, "******");
        System.out.printf("cmd=%s args=%s\n", cmd, Arrays.toString(cmdArgs));
        // 用 try-with-resources 包住客户端：它是 AutoCloseable，异常路径也要把连接关掉 ——
        // 我在这里不手写 finally，是因为漏关一次就会占住服务端一个会话位（admin 通道的会话数是有限的）。
        try (SimpleTcpBinaryClient client = new SimpleTcpBinaryClient(ip, port)) {
            // 连接失败单独捕获并 return（而不是让异常冒到最外层）：连不上服务端是最常见的用法错误
            // （ip/端口敲错），我要给它一句能直接看懂的提示，而不是一串堆栈。
            try {
                client.connect();
            } catch (IOException e) {
                System.err.printf("Can't connect to server(IP=%s,port=%d)\n", ip, port);
                return;
            }
            // 上行：字段顺序与类型前缀长度都是 admin 协议的字节契约，照抄下面这段即可；
            // 我把它和"下行"分成两段注释，是为了让人一眼看出哪部分是发、哪部分是收。
            MyByteBuffer output = new MyByteBuffer(1024, 1024);
            output.putByte(1);// 1 = admin 请求类型；这是协议里的固定值，不是我随手挑的数字
            output.putPrefixedString(user, 1);
            output.putPrefixedString(password, 1);
            output.putPrefixedString(cmd, 2);
            output.putInt(cmdArgs.length);
            for (int i = 0; i < cmdArgs.length; i++) {
                output.putPrefixedString(cmdArgs[i], 4);
            }
            client.writeByteArray(output.getByteArray(output.remaining()));
            // 下行我按"responseType → resultCode → resultDescription"顺序读，
            // 少读/多读一个字段会让后面的字节全部错位（表现是 resultDescription 变成乱码）。
            MyByteBuffer input = new MyByteBuffer(client.readByteArray());
            input.get();// 先丢掉 responseType：admin 的成败看下面的 resultCode，我不拿它做判断
            int resultCode = input.getInt();
            String resultDescription = input.getPrefixedString(4);
            System.out.printf("resultCode=%d\n", resultCode);
            System.out.printf("resultDescription=%s\n", resultDescription);
        } catch (IOException e) {
            e.printStackTrace(System.err);
        }
    }

}
