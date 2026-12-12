package com.zyd.game.gameserver.user.item;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Before;
import org.junit.Test;

import com.zyd.game.misc.item.ItemType;
import com.zyd.game.misc.storage.PlatformWriteModes;
import com.zyd.game.misc.storage.snapshot.SnapshotEntry;
import com.zyd.game.misc.storage.snapshot.SnapshotSource;
import com.zyd.game.misc.storage.snapshot.SnapshotStore;
import com.zyd.game.rpc.peer.PeerCall;
import com.zyd.game.rpc.peer.PeerCallHandler;
import com.zyd.game.rpc.peer.PeerCallRejectedException;
import com.zyd.game.rpc.useritem.ItemSnapshotCodec;
import com.zyd.game.rpc.useritem.ItemSnapshotReply;
import com.zyd.game.rpc.useritem.ItemSnapshotRequest;
import com.zyd.game.rpc.useritem.UserItemCalls;

/**
 * 入站操作 {@code user.item.snapshot} 的行为：能读出两类持有、三种失败分得清。
 *
 * <p>用 {@code PeerBindings} 绑出来的处理器直接调用（{@link PeerCall}），不起 gRPC ——
 * 要验的是「编解码 + 业务判断」，网络层已有它自己的用例。
 *
 * <p>现场真实的故障是「部署漏配物品库」，它的表现如果变成空快照，GM 会把它显示成
 * 「这个玩家背包是空的」。所以 {@code ITEM_STORE_NOT_CONFIGURED} 这条分支单独有用例。
 *
 * <p><b>JUnit 4.12</b>：没有 {@code assertThrows}，期望异常用「try + fail」写法。
 */
public class PeerItemSnapshotOperationTest {

    @Before
    public void registerWriteModes() {
        PlatformWriteModes.ensureRegistered();
    }

    @Test
    public void answersSnapshotWithBothTypes() {
        ItemStore store = new FakeStore(Map.of(
                ItemType.CURRENCY, Map.of(1, 500L, 2, 30L),
                ItemType.PROP, Map.of(42, 3L)));

        ItemSnapshotReply reply = call(handlers(store, ""), 7L);

        assertEquals(7L, reply.userId());
        assertEquals("普通假仓储是兼容路径，不能冒充 owner/version", ItemSnapshotReply.SOURCE_STORE,
                reply.source());
        assertNull(reply.revision());
        assertNull(reply.online());
        assertNull(reply.userExists());
        assertTrue("快照要带读取时刻，否则看的人会以为它是实时的", reply.readAtMs() > 0);
        assertEquals(3, reply.rows().size());
        assertTrue(reply.rows().contains(new ItemSnapshotReply.Row(ItemType.CURRENCY, 1, 500L)));
        assertTrue(reply.rows().contains(new ItemSnapshotReply.Row(ItemType.PROP, 42, 3L)));
    }

    @Test
    public void answersEmptySnapshotForUserWithoutRows() {
        ItemSnapshotReply reply = call(handlers(new FakeStore(Map.of()), ""), 9L);

        assertTrue("没有物品行是正常结论，不是故障", reply.rows().isEmpty());
    }

    @Test
    public void versionedOwnerSnapshotIncludesCacheRevisionAndOnlineExistence() {
        SnapshotStore<Long, ItemSnapshot> snapshots = new SnapshotStore<>("user_item",
                new EmptySnapshotSource());
        SnapshotItemStore store = new SnapshotItemStore(snapshots);
        store.add(7L, ItemType.CURRENCY, 1, 500L);
        Map<String, PeerCallHandler> handlers = PeerItemSnapshotOperation.bind(() -> store, "",
                new PeerItemSnapshotOperation.UserDirectory(userId -> true, userId -> {
                    fail("在线用户已有 userdata，不应再查一次用户库");
                    return false;
                }));

        ItemSnapshotReply reply = call(handlers, 7L);

        assertEquals(ItemSnapshotReply.SOURCE_OWNER, reply.source());
        assertEquals(Long.valueOf(1L), reply.revision());
        assertEquals(ItemSnapshotReply.REVISION_SCOPE_CACHE, reply.revisionScope());
        assertEquals(Boolean.TRUE, reply.online());
        assertEquals(Boolean.TRUE, reply.userExists());
        assertEquals(1, reply.rows().size());

        store.add(7L, ItemType.CURRENCY, 1, 20L);
        ItemSnapshotReply next = call(handlers, 7L);
        assertEquals("同一进程内每次更新都应推进缓存版本", Long.valueOf(2L), next.revision());
        assertTrue(next.rows().contains(new ItemSnapshotReply.Row(ItemType.CURRENCY, 1, 520L)));
    }

    @Test
    public void offlineUserCanHaveEmptyItemsButExistInUserdata() {
        Map<String, PeerCallHandler> handlers = PeerItemSnapshotOperation.bind(
                () -> new FakeStore(Map.of()), "",
                new PeerItemSnapshotOperation.UserDirectory(userId -> false, userId -> true));

        ItemSnapshotReply reply = call(handlers, 9L);

        assertTrue(reply.rows().isEmpty());
        assertEquals(Boolean.FALSE, reply.online());
        assertEquals("无物品行 ≠ 用户不存在", Boolean.TRUE, reply.userExists());
    }

    @Test
    public void missingUserIsExplicitFalseNotInferredFromEmptyRows() {
        Map<String, PeerCallHandler> handlers = PeerItemSnapshotOperation.bind(
                () -> new FakeStore(Map.of()), "",
                new PeerItemSnapshotOperation.UserDirectory(userId -> false, userId -> false));

        ItemSnapshotReply reply = call(handlers, 404L);

        assertTrue(reply.rows().isEmpty());
        assertEquals(Boolean.FALSE, reply.userExists());
    }

    @Test
    public void userDirectoryFailurePropagatesInsteadOfClaimingMissing() {
        Map<String, PeerCallHandler> handlers = PeerItemSnapshotOperation.bind(
                () -> new FakeStore(Map.of()), "",
                new PeerItemSnapshotOperation.UserDirectory(userId -> false, userId -> {
                    throw new IllegalStateException("userdata 库不可用");
                }));

        try {
            call(handlers, 7L);
            fail("用户存在性查询失败必须让整个快照失败，不能回 false");
        } catch (IllegalStateException e) {
            assertEquals("userdata 库不可用", e.getMessage());
        }
    }

    @Test
    public void rejectsWhenStoreNotConfigured() {
        // 部署漏配物品库：必须明确回「没配」，不能回空快照（那会被显示成空背包）。
        try {
            call(handlers(null, ""), 7L);
            fail("未配置物品库时必须拒绝，而不是回空快照");
        } catch (PeerCallRejectedException e) {
            assertEquals("ITEM_STORE_NOT_CONFIGURED", e.reason());
        }
    }

    @Test
    public void rejectsNonPositiveUserId() {
        try {
            call(handlers(new FakeStore(Map.of()), ""), 0L);
            fail("userId<=0 永远查不到行，必须在业务之前拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_REQUEST", e.reason());
        }
    }

    @Test
    public void rejectsWrongToken() {
        Map<String, PeerCallHandler> handlers = handlers(new FakeStore(Map.of()), "secret");

        try {
            invoke(handlers, new ItemSnapshotRequest(7L), "wrong");
            fail("口令不匹配必须拒绝");
        } catch (PeerCallRejectedException e) {
            assertEquals("BAD_TOKEN", e.reason());
        }
        assertEquals(ItemSnapshotReply.SOURCE_STORE,
                invoke(handlers, new ItemSnapshotRequest(7L), "secret").source());
    }

    @Test
    public void storeFailurePropagatesAsFailureNotEmptySnapshot() {
        ItemStore failing = new ItemStore() {
            @Override
            public Map<Integer, Long> read(long userId, ItemType type) {
                throw new IllegalStateException("库连不上");
            }

            @Override
            public void add(long userId, ItemType type, int defineId, long amount) {
                throw new UnsupportedOperationException("读快照不该写");
            }

            @Override
            public boolean subtract(long userId, ItemType type, int defineId, long amount) {
                throw new UnsupportedOperationException("读快照不该写");
            }
        };

        try {
            call(handlers(failing, ""), 7L);
            fail("读失败要抛出去，由框架折成 FAILED；回空快照会让 GM 显示空背包");
        } catch (IllegalStateException e) {
            assertEquals("库连不上", e.getMessage());
        }
    }

    @Test
    public void operationNameMatchesContract() {
        assertTrue("登记用的名字必须与契约推导一致，否则对端只会看到 UNSUPPORTED",
                PeerItemSnapshotOperation.bind(null, "").containsKey("user.item.snapshot"));
        assertEquals(UserItemCalls.OPERATION, PeerItemSnapshotOperation.OPERATION);
    }

    private static Map<String, PeerCallHandler> handlers(ItemStore store, String token) {
        return PeerItemSnapshotOperation.bind(() -> store, token);
    }

    private static ItemSnapshotReply call(Map<String, PeerCallHandler> handlers, long userId) {
        return invoke(handlers, new ItemSnapshotRequest(userId), "");
    }

    private static ItemSnapshotReply invoke(Map<String, PeerCallHandler> handlers,
                                            ItemSnapshotRequest request, String token) {
        PeerCallHandler handler = handlers.get(UserItemCalls.OPERATION);
        Map<String, String> context = (token == null || token.isEmpty()) ? Map.of() : Map.of("token", token);
        ItemSnapshotCodec codec = new ItemSnapshotCodec();
        byte[] replyPayload;
        try {
            replyPayload = handler.handle(new PeerCall(UserItemCalls.OPERATION, context,
                    codec.encodeRequest(new Object[] {request}))).payload();
        } catch (RuntimeException e) {
            // 拒绝（BAD_TOKEN / BAD_REQUEST / ITEM_STORE_NOT_CONFIGURED）与业务异常都从这里出去，
            // 用例按类型断言。
            throw e;
        } catch (Exception e) {
            // PeerCallHandler 声明了受检 Exception；本用例里出现就说明框架契约被改了。
            throw new IllegalStateException("处理器抛了受检异常（契约不应声明 checked）", e);
        }
        // 处理器返回的是已编码字节；用同一个 codec 解回对象，等价于对端的解码路径。
        return (ItemSnapshotReply) codec.decodeReply(replyPayload);
    }

    /** 首次加载为空的快照源；本测试的写入只发生在缓存里。 */
    private static final class EmptySnapshotSource implements SnapshotSource<Long, ItemSnapshot> {

        @Override
        public ItemSnapshot load(Long userId) {
            return ItemSnapshot.empty();
        }

        @Override
        public void write(List<SnapshotEntry<Long, ItemSnapshot>> entries) {
            throw new UnsupportedOperationException("快照查询用例不应刷库");
        }

        @Override
        public Map<String, Object> encode(SnapshotEntry<Long, ItemSnapshot> entry) {
            return Map.of("userId", entry.key(), "state", entry.value().encode());
        }

        @Override
        public SnapshotEntry<Long, ItemSnapshot> decode(Map<String, Object> entry) {
            throw new UnsupportedOperationException("本用例不读溢出恢复文件");
        }
    }

    /** 只实现读的仓储：本操作用不到写方法。 */
    private static final class FakeStore implements ItemStore {
        private final Map<ItemType, Map<Integer, Long>> holdings = new LinkedHashMap<>();

        private FakeStore(Map<ItemType, Map<Integer, Long>> holdings) {
            this.holdings.putAll(holdings);
        }

        @Override
        public Map<Integer, Long> read(long userId, ItemType type) {
            return holdings.getOrDefault(type, Map.of());
        }

        @Override
        public void add(long userId, ItemType type, int defineId, long amount) {
            throw new UnsupportedOperationException("读快照不该写");
        }

        @Override
        public boolean subtract(long userId, ItemType type, int defineId, long amount) {
            throw new UnsupportedOperationException("读快照不该写");
        }
    }
}
