package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.cli.FleetMain;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.StubGameServer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 对着<b>替身游戏服</b>跑一轮舰队压测 —— 无需真实游戏服就能把整套流程走通并留下结果。
 * <p>
 * 为什么需要一个单独的入口（而不是让人直接跑 {@link FleetMain}）：
 * 印证书面结论最怕的是"跑不起来所以没跑"。这个入口自己把替身服务器起起来，
 * <b>不依赖任何外部设施</b>，所以在任何机器上、任何时候都能跑一遍并得到一份留底。
 * 默认跑 {@code idle} 脚本（只登录、不发业务消息），验证协议帧、Protobuf 编解码、
 * 连接层状态机、舰队编排、指标与报告 —— 除了"真实业务耗时"以外的<b>每一层</b>。
 * <p>
 * 要演练带业务请求的脚本，需要替身服务器认识对应命令；本工具只提供登录应答，
 * 因此默认配置与示例都用 {@code --script=idle}。
 *
 * <h2>它验证不了什么（很重要）</h2>
 * 替身服务器回一条消息只要几百微秒，而真实服要查 DB/Redis、跑 Actor 业务逻辑。
 * 所以这里跑出来的吞吐<b>不代表真实承载量</b>，只用来确认工具链本身是对的。
 * 真实承载量必须在真实游戏服上测（把 {@link RunFleet} 的 {@code --host/--port} 换掉）。
 *
 * <h2>用法</h2>
 * 在 IDE 里直接 Run 本类。结果落在 {@code platform-results/<时间戳>-fleet/}。
 */
public final class RunFleetAgainstStub {

    /**
     * 演练规模。刻意小：目的是"证明流程通"，不是"压出极限"。
     * <p>
     * 想知道本机能开出多少连接时，把 {@code --players} 往上加（例如 1000），
     * 看报告里的"峰值在线"是否还能达到配置值 ——
     * 那个数字告诉你"压测端自己的上限"，是后续所有结论的分辨率下限。
     */
    private static final String[] ARGS = {
            "--players=30",
            "--script=idle",
            "--duration=10",
            "--stagger=2",
            "--account=stubbench",
    };

    private RunFleetAgainstStub() {
    }

    public static void main(String[] args) throws Exception {
        Path results = locateModuleDir().resolve("results");
        System.out.println("桩服务器演练：结果目录 " + results.toAbsolutePath());
        System.out.println();

        PbCodec codec = PbCodec.load();
        // 替身服务器在本进程内起，端口由系统分配，再通过 --host/--port 交给舰队。
        try (StubGameServer server = StubGameServer.loginOk(codec)) {
            // 允许从命令行覆盖演练参数（例如 --sweep=30,150,600 做逐档位扫描），
            // 没给参数时用 ARGS 里的默认规模。
            List<String> effective = new ArrayList<>(
                    args.length == 0 ? List.of(ARGS) : List.of(args));
            effective.add("--host=127.0.0.1");
            effective.add("--port=" + server.port());
            effective.add("--path=" + StubGameServer.DEFAULT_PATH);
            // zoneId 必须显式给：fleet.xml 默认是 auto（查 resource 库），
            // 而替身服务器的端口是随机分配的，库里当然查不到它 —— 不覆盖就会在开跑前报错。
            // 替身服务器不回校验 zoneId（原样回显），所以填 1 就行。
            effective.add("--zone=1");
            effective.add("--results=" + results);

            System.out.println("桩服务器已启动: " + server.uri());
            System.out.println();
            FleetMain.main(effective.toArray(new String[0]));

            System.out.println();
            System.out.println("桩服务器统计：连接 " + server.connections()
                    + "，收到字节 " + server.bytesReceived());
        }
    }

    /**
     * 从当前目录向上找到本模块目录（IDE 的工作目录可能是模块目录，也可能是仓库根）。
     * <p>
     * <b>为什么按"包路径"找而不是按目录名找</b>：目录名是 {@code windowbench}，
     * 按名字找在其它工作目录下可能退化到别的模块；用
     * {@code src/main/java/com/zyd/game/windowbench} 是否存在来认模块更稳。
     */
    private static Path locateModuleDir() {
        Path current = Path.of("").toAbsolutePath();
        Path packageMarker = Path.of("src", "main", "java", "com", "zyd", "game", "windowbench");
        for (Path cursor = current; cursor != null; cursor = cursor.getParent()) {
            if (Files.isDirectory(cursor.resolve(packageMarker))) {
                return cursor;
            }
            Path nested = cursor.resolve("windowbench");
            if (Files.isDirectory(nested.resolve(packageMarker))) {
                return nested;
            }
        }
        return current;
    }
}
