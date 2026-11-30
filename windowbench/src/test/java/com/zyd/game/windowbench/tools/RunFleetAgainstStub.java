package com.zyd.game.windowbench.tools;

import com.zyd.game.windowbench.cli.FleetMain;
import com.zyd.game.windowbench.client.PbCodec;
import com.zyd.game.windowbench.client.StubGameServer;
import com.zyd.game.windowbench.fleet.Scripts;
import com.zyd.game.windowbench.fleet.sworn.SwornProtocol;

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
 * 它验证的是协议帧、Protobuf 编解码、连接层状态机、舰队编排、指标与报告 ——
 * 除了"真实业务耗时"以外的<b>每一层</b>。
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
            "--script=sworn-read",
            "--duration=10",
            "--stagger=2",
            "--account=stubbench",
    };

    /**
     * 选择替身服务器的行为。
     * <p>
     * 为什么需要它：多玩家交互（A 建队 → B 加入）只有在<b>有状态</b>的替身上才能验证 ——
     * {@code swornOk} 是无状态的，它对"B 申请了一个不存在的队"也会回成功，
     * 于是演练看起来通过、实际什么都没验。
     * <p>
     * 这个参数由本工具自己消费（不会传给舰队），所以它可以放在参数列表任意位置。
     */
    private static final String STUB_ARG_PREFIX = "--stub=";

    private RunFleetAgainstStub() {
    }

    public static void main(String[] args) throws Exception {
        Path results = locateModuleDir().resolve("results");
        System.out.println("桩服务器演练：结果目录 " + results.toAbsolutePath());
        System.out.println();

        // 先把 --stub=... 摘出来：它是本工具的开关，舰队不认它（传下去会变成"未知选项"）。
        String stubKind = "swornOk";
        List<String> fleetArgs = new ArrayList<>();
        for (String arg : args) {
            if (arg.startsWith(STUB_ARG_PREFIX)) {
                stubKind = arg.substring(STUB_ARG_PREFIX.length());
            } else {
                fleetArgs.add(arg);
            }
        }

        // 替身服务器在本进程内起，端口由系统分配，再通过 --host/--port 交给舰队。
        try (StubGameServer server = startStub(stubKind)) {
            // 允许从命令行覆盖演练参数（例如 --sweep=30,150,600 做逐档位扫描），
            // 没给参数时用 ARGS 里的默认规模。
            List<String> effective = new ArrayList<>(
                    fleetArgs.isEmpty() ? List.of(ARGS) : fleetArgs);
            effective.add("--host=127.0.0.1");
            effective.add("--port=" + server.port());
            effective.add("--path=" + StubGameServer.DEFAULT_PATH);
            // zoneId 必须显式给：fleet.xml 默认是 auto（查 resource 库），
            // 而替身服务器的端口是随机分配的，库里当然查不到它 —— 不覆盖就会在开跑前报错。
            // 替身服务器不回校验 zoneId（原样回显），所以填 1 就行。
            effective.add("--zone=1");
            effective.add("--results=" + results);

            System.out.println("桩服务器已启动: " + server.uri() + "（行为 " + stubKind + "）");
            System.out.println();
            FleetMain.main(effective.toArray(new String[0]));

            System.out.println();
            System.out.println("桩服务器统计：连接 " + server.connections()
                    + "，收到字节 " + server.bytesReceived()
                    + "，结义信息请求 " + server.received(SwornProtocol.CMD_INFO) + " 条");
            if (!server.swornTeams().isEmpty()) {
                // 多玩家交互的演练要能"看见闭环"：每个队几个人，一眼可读。
                System.out.println("结义小队：" + server.swornTeams().size() + " 个，成员数分布 "
                        + server.swornTeams().values().stream()
                        .collect(java.util.stream.Collectors.groupingBy(
                                List::size, java.util.TreeMap::new, java.util.stream.Collectors.counting())));
            }
        }
    }

    /**
     * 按名字起替身服务器。
     *
     * @param kind {@code swornOk}（无状态，默认）或 {@code swornTeamPair}（有状态，多玩家交互用）
     */
    private static StubGameServer startStub(String kind) throws Exception {
        PbCodec codec = PbCodec.load();
        return switch (kind) {
            case "swornOk" -> StubGameServer.swornOk(codec);
            case "swornTeamPair" -> StubGameServer.swornTeamPair(codec);
            default -> throw new IllegalArgumentException("不认识的 --stub=" + kind
                    + "；可用 swornOk（无状态）/ swornTeamPair（有状态，多玩家交互）");
        };
    }

    /**
     * 从当前目录向上找到本模块目录（IDE 的工作目录可能是模块目录，也可能是仓库根）。
     * <p>
     * <b>为什么按"包路径"找而不是按目录名找</b>（2026-10-12 修）：原版按字面量
     * {@code 原版压测工具} 往上找，而自有副本的目录名是 {@code windowbench} ——
     * 于是会一路找到<b>别的模块目录</b>，
     * 结果被写到原版的 {@code platform-results/} 下，本副本的 {@code platform-results/} 永远是空的。
     * 这种"结果落到别的模块"不会报错，只会让人下次找不到文件。
     * 判据：用 {@code src/main/java/<本模块包路径>} 是否存在来认模块，两份副本都能各自命中自己。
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
