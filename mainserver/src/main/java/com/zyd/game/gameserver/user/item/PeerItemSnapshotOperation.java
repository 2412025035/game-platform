package com.zyd.game.gameserver.user.item;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.peer.contract.PeerBindings;
import com.zyd.game.rpc.useritem.ItemSnapshotReply;
import com.zyd.game.rpc.useritem.ItemSnapshotRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;
import com.zyd.game.rpc.useritem.UserItemContract;
import com.zyd.game.gameserver.peer.PeerOperations;

/**
 * <b>入站操作 {@code user.item.snapshot}：回答某个用户的物品快照</b>（ITEM02 的读侧）。
 *
 * <h2>它做什么</h2>
 * 只读：按 {@link ItemStore} 读出该用户的 {@code currency} 与 {@code prop} 两类持有，
 * 原样回一份带来源与读取时刻的快照。
 *
 * <h2>三种失败必须区分开</h2>
 * <ul>
 *   <li><b>本进程没配物品库</b> → {@code REJECTED/ITEM_STORE_NOT_CONFIGURED}。
 *       不能回空快照：那会让 GM 把「部署漏配」显示成「这个玩家背包是空的」；</li>
 *   <li><b>参数非法</b> → {@code REJECTED/BAD_REQUEST}；</li>
 *   <li><b>库读失败</b> → 原样抛（框架折成 {@code FAILED}）。读失败是故障，不是「没有物品」。</li>
 * </ul>
 *
 * <h2>为什么读的是持久化而不是所有者内存</h2>
 * 当前用户串行上下文还没有承接库存（ITEM03 的原子提交是它上线的前置），所以这一版
 * 只能读已落库的值，并把来源标成 {@link ItemSnapshotReply#SOURCE_STORE}。
 * 在线玩家的在途变更会表现为「快照略旧」，读的人能从 {@code readAtMs} 看出来 ——
 * 这比让调用方以为它是实时值要好。
 *
 * <h2>为什么登记时用 {@code Supplier} 拿仓储</h2>
 * 登记发生在启动早期（{@code PeerService} 启动之前），物品库的池也在装配阶段建；
 * 用取值器而不是直接传实例，避免把「谁先初始化」变成隐性的前置条件。
 *
 * <p><b>并发</b>：{@link ItemStore} 必须线程安全（快照仓储与缓存都是线程安全的，满足）。
 */
public final class PeerItemSnapshotOperation {

    /** 操作名：与契约推导出的名字一致（见 {@code UserItemCalls.OPERATION}）。 */
    public static final String OPERATION = UserItemCalls.OPERATION;

    /** 物品仓储取值器；返回 {@code null} 表示本进程没有配置物品库。 */
    public interface StoreLookup {
        ItemStore storeOrNull();
    }

    /** 在线判定；生产走 UserService，测试可注入确定性结果。 */
    public interface OnlineCheck {
        boolean isOnline(long userId);
    }

    /** 用户主数据存在性查询；不得用物品行是否为空代替。 */
    public interface UserExistsCheck {
        boolean exists(long userId);
    }

    /** 可选的用户目录信息；两个端口都为空时，应答中的 online / userExists 为 null。 */
    public record UserDirectory(OnlineCheck onlineCheck, UserExistsCheck existsCheck) {

        public static UserDirectory unavailable() {
            return new UserDirectory(null, null);
        }
    }

    private PeerItemSnapshotOperation() {
    }

    /**
     * 登记入站操作。<b>必须在 {@code PeerService} 启动之前调</b>。
     *
     * @param lookup        物品仓储取值器（生产实现见 {@code EngineRuntimeExtension}）
     * @param expectedToken 期望口令；空串 = 不校验（与 {@code user.call.kickOut} 同一口径）
     */
    public static void register(StoreLookup lookup, String expectedToken) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    /** 绑定出处理器表（包内可见：用例要测口令与未配置分支，而不碰进程级的 {@code PeerOperations}）。 */
    static Map<String, PeerCallHandler> bind(StoreLookup lookup, String expectedToken) {
        return bind(lookup, expectedToken, UserDirectory.unavailable());
    }

    /** 生产/完整测试入口：附加在线状态与用户主数据存在性。 */
    public static void register(StoreLookup lookup, String expectedToken, UserDirectory directory) {
        for (Map.Entry<String, PeerCallHandler> entry : bind(lookup, expectedToken, directory).entrySet()) {
            PeerOperations.register(entry.getKey(), entry.getValue());
        }
    }

    static Map<String, PeerCallHandler> bind(StoreLookup lookup, String expectedToken,
                                             UserDirectory directory) {
        String token = expectedToken == null ? "" : expectedToken.trim();
        UserDirectory effective = directory == null ? UserDirectory.unavailable() : directory;
        Map<String, PeerCallHandler> handlers = PeerBindings.bind(UserItemContract.class,
                new SnapshotService(lookup, effective), UserItemCalls.codecs());
        if (token.isEmpty()) {
            return handlers;
        }
        Map<String, PeerCallHandler> guarded = new LinkedHashMap<>();
        for (Map.Entry<String, PeerCallHandler> entry : handlers.entrySet()) {
            PeerCallHandler delegate = entry.getValue();
            guarded.put(entry.getKey(), call -> {
                if (!token.equals(call.contextOrEmpty("token"))) {
                    // 读快照也算敏感：它能被用来判断某个 id 是否是真实玩家。
                    throw new PeerCallRejectedException("BAD_TOKEN",
                            "口令不匹配：user.item.snapshot 只接受配置里 token 一致的对端");
                }
                return delegate.handle(call);
            });
        }
        return guarded;
    }

    /** 契约实现：取值 → 读两类持有 → 组快照。包内可见，用例可直接构造。 */
    static final class SnapshotService implements UserItemContract {

        private final StoreLookup lookup;

        private final UserDirectory directory;

        SnapshotService(StoreLookup lookup, UserDirectory directory) {
            this.lookup = lookup;
            this.directory = directory;
        }

        @Override
        public ItemSnapshotReply snapshot(ItemSnapshotRequest request) {
            if (request == null) {
                throw new PeerCallRejectedException("BAD_REQUEST", "缺少快照请求");
            }
            if (request.userId() <= 0) {
                // 早期拦住：userId<=0 在库里永远查不到行，回空快照会被当成「这个玩家没物品」。
                throw new PeerCallRejectedException("BAD_REQUEST", "userId 必须为正：" + request.userId());
            }
            ItemStore store = lookup == null ? null : lookup.storeOrNull();
            if (store == null) {
                throw new PeerCallRejectedException("ITEM_STORE_NOT_CONFIGURED",
                        "本进程未配置物品库（-D" + ItemStoreConfig.CONFIG_PATH_PROPERTY
                                + "），无法回答物品快照；不要把它当成「没有物品」");
            }
            long readAtMs = System.currentTimeMillis();
            long userId = request.userId();
            List<ItemSnapshotReply.Row> rows = new ArrayList<>();
            Long revision = null;
            String revisionScope = null;
            String source = ItemSnapshotReply.SOURCE_STORE;

            if (store instanceof SnapshotItemStore snapshotStore) {
                // 一次取同一不可变状态 + 版本；不能按类型多次 read 后拼成跨版本快照。
                SnapshotStore.VersionedValue<ItemSnapshot> versioned =
                        snapshotStore.snapshots().getVersioned(userId);
                revision = versioned.version();
                revisionScope = ItemSnapshotReply.REVISION_SCOPE_CACHE;
                source = ItemSnapshotReply.SOURCE_OWNER;
                versioned.value().rows().forEach(row -> rows.add(
                        new ItemSnapshotReply.Row(row.type(), row.defineId(), row.amount())));
            } else {
                for (ItemType type : ItemType.values()) {
                    store.read(userId, type).forEach((defineId, amount) ->
                            rows.add(new ItemSnapshotReply.Row(type, defineId, amount)));
                }
            }
            if (rows.size() > ItemSnapshotReply.MAX_ROWS) {
                // 契约的行数上限在编码端也会校验；提前拒绝能给出「行太多」而不是「编码失败」。
                throw new PeerCallRejectedException("TOO_MANY_ROWS",
                        "用户 " + userId + " 的快照有 " + rows.size() + " 行，超过上限 "
                                + ItemSnapshotReply.MAX_ROWS);
            }

            Boolean online = directory.onlineCheck() == null
                    ? null : directory.onlineCheck().isOnline(userId);
            Boolean userExists;
            if (directory.existsCheck() == null) {
                userExists = null;
            } else if (Boolean.TRUE.equals(online)) {
                // 在线用户必然已有 userdata；同时避免一次不必要的分片查询。
                userExists = true;
            } else {
                // 查询异常直接向上抛 = 本次快照失败；绝不能吞掉异常后回 false（那等于宣称用户不存在）。
                userExists = directory.existsCheck().exists(userId);
            }
            return new ItemSnapshotReply(userId, source, readAtMs, revision, revisionScope,
                    online, userExists, rows);
        }
    }
}
