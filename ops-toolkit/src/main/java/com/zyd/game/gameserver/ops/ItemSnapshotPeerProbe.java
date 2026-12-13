package com.zyd.game.gameserver.ops;

import java.util.Optional;

import com.zyd.game.gameserver.peer.PeerService;
import com.zyd.game.gameserver.user.item.ItemSnapshot;
import com.zyd.game.gameserver.user.item.ItemStoreConfig;
import com.zyd.game.gameserver.user.item.PeerItemSnapshotOperation;
import com.zyd.game.gameserver.user.item.SnapshotItemStore;
import com.zyd.game.gameserver.warzone.EngineLogSink;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;

/**
 * <b>只用互调服务端 + 物品库</b>的探针：给跨进程验证 {@code user.item.snapshot} 用。
 *
 * <h2>为什么不直接用 {@code ServerLauncherProbe}</h2>
 * 那条路要起整套引擎（配置目录、区服、登录链、Redis…），为了验一个只读查询，
 * 失败时会同时有十几个可能原因。这里只装三样东西：{@code ItemStoreConfig}、
 * {@code PeerItemSnapshotOperation}、{@code PeerService} —— 出问题时能一眼看出是哪一样。
 *
 * <p><b>它不证明什么</b>：本探针<b>不经过</b> {@code ItemStoreExtension} / {@code PeerExtension} 的装配，
 * 所以它证明的是「契约 + 编解码 + 业务实现 + 互调层 + 真实库」这条链，
 * 而不是「引擎级组合根把它装对了」。后者的证据是 {@code ItemStoreExtension} 的物品装配与
 * {@code PeerExtension} 的操作登记，以及全量构建。
 *
 * <h2>需要的系统属性</h2>
 * <ul>
 *   <li>{@code -Dcom.zyd.game.peer.serviceConfigPath=<properties>}（键 {@code listenPort}）——
 *       缺了它就只打一行「未配置」，探针会明确失败而不是静默等待；</li>
 *   <li>{@code -Dcom.zyd.game.itemStoreConfigPath=<properties>}（键 {@code url/user/password/driver}）——
 *       缺了它操作仍会登记，但查询会回 {@code ITEM_STORE_NOT_CONFIGURED}。</li>
 * </ul>
 *
 * <h2>输出标记（给验证脚本判读）</h2>
 * <pre>
 * PROBE_STORE configured=true|false
 * PROBE_PEER_READY port=&lt;实际监听端口&gt; operations=[...]
 * PROBE_HOLD_DONE
 * </pre>
 *
 * <p><b>退出码</b>：0 正常持有结束并关闭；2 参数/配置错误；1 其它失败。
 */
public final class ItemSnapshotPeerProbe {

    private static final int EXIT_OK = 0;

    private static final int EXIT_FAIL = 1;

    private static final int EXIT_USAGE = 2;

    private static final int DEFAULT_HOLD_SECONDS = 120;

    private ItemSnapshotPeerProbe() {
    }

    public static void main(String[] args) throws Exception {
        int holdSeconds = DEFAULT_HOLD_SECONDS;
        String token = "";
        for (String arg : args) {
            if (arg.startsWith("--hold-seconds=")) {
                holdSeconds = Integer.parseInt(arg.substring("--hold-seconds=".length()).trim());
            } else if (arg.startsWith("--token=")) {
                token = arg.substring("--token=".length()).trim();
            } else if ("--help".equals(arg)) {
                System.out.println("用法：ItemSnapshotPeerProbe [--hold-seconds=120] [--token=...]");
                System.out.println("  需要 -D" + PeerService.class.getSimpleName() + " 见类注释的两个系统属性");
                return;
            } else {
                System.err.println("不认识的参数：" + arg);
                System.exit(EXIT_USAGE);
                return;
            }
        }
        if (holdSeconds <= 0) {
            System.err.println("--hold-seconds 必须为正（不提供「立刻退出」：那样对端还没来得及连）");
            System.exit(EXIT_USAGE);
            return;
        }

        Optional<ItemStoreConfig> store = ItemStoreConfig.loadConfigured();
        System.out.println("PROBE_STORE configured=" + store.isPresent());

        // 与 ItemStoreExtension 的装配同源：快照仓储包一层 SnapshotStore 缓存后才是 ItemStore。
        SnapshotItemStore itemStore = store
                .map(config -> new SnapshotItemStore(
                        new SnapshotStore<Long, ItemSnapshot>("user_item", config.snapshotSource())))
                .orElse(null);
        PeerItemSnapshotOperation.register(() -> itemStore, token);

        Optional<PeerService> peerService = PeerService.startIfConfigured(new EngineLogSink());
        if (peerService.isEmpty()) {
            // 明确失败：不配置端口时干等只会让调用方以为是网络问题。
            System.err.println("PROBE_FAIL 未配置 -D" + com.zyd.game.gameserver.peer.PeerServiceConfig.CONFIG_PATH_PROPERTY
                    + "（键 listenPort），本探针没有可连的端口");
            store.ifPresent(ItemStoreConfig::close);
            System.exit(EXIT_FAIL);
            return;
        }

        try (PeerService service = peerService.get()) {
            System.out.println("PROBE_PEER_READY port=" + service.port() + " operations=" + service.operations());
            Thread.sleep(holdSeconds * 1000L);
            System.out.println("PROBE_HOLD_DONE");
        } finally {
            store.ifPresent(ItemStoreConfig::close);
        }
        System.exit(EXIT_OK);
    }
}
