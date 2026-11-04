package com.zyd.game.engine.transport.kcp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.zyd.game.engine.api.log.EngineLogger;
import com.zyd.game.engine.api.session.SessionIdentifier;

/**
 * <b>每会话 KCP 密钥</b>的登记表（引擎级）：登录时按“PSK + 凭证”派生一把会话密钥并登记，
 * 入站解密时按线上明文头里的 keyId 找回它。
 *
 * <h2>为什么是引擎级而不是逐端点</h2>
 * 派生发生在业务登录（{@code completeLogin}）时，那时还不知道客户端会连哪个 KCP 端点。
 * 所以本表按 keyId 索引，<b>所有 KCP 端点共用</b>；每个端点解密时都来这里查。
 *
 * <h2>生命周期（谁负责摘）</h2>
 * 条目绑定<b>可靠会话</b>：可靠会话关闭时由 {@code KcpSessionManager.onReliableSessionClosed}
 * 调 {@link #removeByReliableSession(int)} 摘掉（与认领凭证的 D5 同一时点）。
 * <b>事件可能被丢</b>（{@code submitNonCritical} 关服时允许丢弃），所以还有两道兜底：
 * <ul>
 *   <li><b>容量上限</b> {@link #MAX_ENTRIES}：满了先清过期、再淘汰最老的一条（登录不会因为表满而失败）；</li>
 *   <li><b>最大存活</b> {@link #MAX_AGE_MS}：超过 24 小时的一律视为死会话（可靠会话的空闲踢出远早于它）。</li>
 * </ul>
 *
 * <h2>keyId 冲突</h2>
 * keyId 是派生的 31 位值；会话数到 10 万时按生日问题会有约 2 次冲突。**冲突不能覆盖**：
 * 两个会话的钥匙不同，覆盖会让先来的那条永远解不开。所以这里同一个 keyId 允许挂
 * <b>多条</b>条目，入站路径逐个尝试（AEAD 解错钥匙会认证失败，代价只是一次解密尝试）。
 *
 * <h2>并发约定</h2>
 * 登录（业务线程）写、入站（EventLoop）读、会话关闭（会话线程）删。全部用
 * {@link ConcurrentHashMap} + {@link CopyOnWriteArrayList}；{@code entryCount} 是近似值
 * （只用于容量判断，不需要精确）。
 */
public final class KcpSessionKeyRegistry {

    /**
     * 容量上限。取值判据：一条条目约 100 字节（key + 两个 id + 时间戳），10 万条约 10MB；
     * 而正常部署的并发会话数远小于它 —— 它是“事件全丢时的兜底”，不是容量规划值。
     */
    public static final int MAX_ENTRIES = 100_000;

    /** 单条密钥的最大存活时间：24 小时。可靠会话的空闲踢出通常远早于此。 */
    static final long MAX_AGE_MS = TimeUnit.HOURS.toMillis(24);

    private final ConcurrentHashMap<Integer, List<Entry>> byKeyId =
            new ConcurrentHashMap<Integer, List<Entry>>();

    private final ConcurrentHashMap<Integer, List<Integer>> keyIdsBySession =
            new ConcurrentHashMap<Integer, List<Integer>>();

    private final AtomicInteger entryCount = new AtomicInteger();

    /** 本引擎所有启用 {@code perSessionKeys} 的 KCP 端点的 PSK（派生用的根）。 */
    private final List<KcpAead> psks;

    private volatile long lastPruneMs;

    /**
     * @param psks 本引擎所有启用每会话密钥的端点的 PSK（不能为空；空列表时 {@link #issue} 什么都不做）
     */
    public KcpSessionKeyRegistry(List<KcpAead> psks) {
        this.psks = psks == null ? Collections.<KcpAead>emptyList()
                : new ArrayList<KcpAead>(psks);
    }

    /**
     * 为一条可靠会话登记每会话密钥（每个 PSK 一条；多个端点不同 PSK 时会有多条）。
     *
     * @param ticket   登录凭证（16 字节；{@code completeLogin} 刚签发的那张）
     * @param reliable 签发它的可靠会话
     */
    public void issue(byte[] ticket, SessionIdentifier reliable) {
        if (psks.isEmpty() || ticket == null || reliable == null) {
            return;
        }
        pruneIfNeeded();
        for (KcpAead psk : psks) {
            if (entryCount.get() >= MAX_ENTRIES) {
                evictOldest();
            }
            KcpAead derived = KcpSessionKeys.derive(psk, ticket);
            Entry entry = new Entry(derived, reliable.getSessionIdKey(), System.currentTimeMillis());
            byKeyId.compute(derived.keyId(), (keyId, existing) -> {
                List<Entry> list = existing == null ? new CopyOnWriteArrayList<Entry>() : existing;
                list.add(entry);
                return list;
            });
            keyIdsBySession.compute(reliable.getSessionIdKey(), (sessionId, existing) -> {
                List<Integer> list = existing == null ? new CopyOnWriteArrayList<Integer>() : existing;
                if (!list.contains(derived.keyId())) {
                    list.add(derived.keyId());
                }
                return list;
            });
            entryCount.incrementAndGet();
        }
    }

    /**
     * 按 keyId 取所有候选密钥（正常情况下 1 条；冲突时多条）。
     *
     * @return 只读列表（可能为空；调用方按顺序尝试解密）
     */
    public List<KcpAead> resolveAll(int keyId) {
        List<Entry> entries = byKeyId.get(keyId);
        if (entries == null || entries.isEmpty()) {
            return Collections.emptyList();
        }
        List<KcpAead> keys = new ArrayList<KcpAead>(entries.size());
        for (Entry entry : entries) {
            keys.add(entry.key);
        }
        return keys;
    }

    /** 可靠会话关闭时摘掉它名下的所有密钥（幂等）。 */
    public void removeByReliableSession(int sessionIdKey) {
        List<Integer> keyIds = keyIdsBySession.remove(sessionIdKey);
        if (keyIds == null) {
            return;
        }
        for (Integer keyId : keyIds) {
            List<Entry> entries = byKeyId.get(keyId);
            if (entries == null) {
                continue;
            }
            for (Entry entry : entries) {
                if (entry.sessionIdKey == sessionIdKey && entries.remove(entry)) {
                    entryCount.decrementAndGet();
                }
            }
            if (entries.isEmpty()) {
                byKeyId.remove(keyId, entries);
            }
        }
    }

    /** 当前登记条数（近似值；用于观测与用例）。 */
    public int size() {
        return entryCount.get();
    }

    // ------------------------------------------------------------------ 内部

    private void pruneIfNeeded() {
        if (entryCount.get() < MAX_ENTRIES * 9 / 10) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastPruneMs < TimeUnit.MINUTES.toMillis(1)) {
            return;
        }
        lastPruneMs = now;
        for (Integer keyId : byKeyId.keySet()) {
            List<Entry> entries = byKeyId.get(keyId);
            if (entries == null) {
                continue;
            }
            for (Entry entry : entries) {
                if (now - entry.createdAtMs > MAX_AGE_MS && entries.remove(entry)) {
                    entryCount.decrementAndGet();
                    removeKeyIdFromSession(entry.sessionIdKey, keyId);
                }
            }
            if (entries.isEmpty()) {
                byKeyId.remove(keyId, entries);
            }
        }
    }

    /** 容量兜底：淘汰全局最老的一条（O(n)，只在表满时发生）。 */
    private void evictOldest() {
        Integer oldestKeyId = null;
        Entry oldest = null;
        for (Integer keyId : byKeyId.keySet()) {
            List<Entry> entries = byKeyId.get(keyId);
            if (entries == null) {
                continue;
            }
            for (Entry entry : entries) {
                if (oldest == null || entry.createdAtMs < oldest.createdAtMs) {
                    oldest = entry;
                    oldestKeyId = keyId;
                }
            }
        }
        if (oldest == null || oldestKeyId == null) {
            return;
        }
        List<Entry> entries = byKeyId.get(oldestKeyId);
        if (entries != null && entries.remove(oldest)) {
            entryCount.decrementAndGet();
            removeKeyIdFromSession(oldest.sessionIdKey, oldestKeyId);
            EngineLogger.defaultLog.warn("<KcpSessionKeyRegistry> 每会话密钥表已满（{} 条），"
                    + "淘汰最老的一条（sessionId={}）：说明可靠会话关闭事件丢了或会话数超过设计值。",
                    MAX_ENTRIES, oldest.sessionIdKey);
        }
        if (entries != null && entries.isEmpty()) {
            byKeyId.remove(oldestKeyId, entries);
        }
    }

    private void removeKeyIdFromSession(int sessionIdKey, int keyId) {
        keyIdsBySession.computeIfPresent(sessionIdKey, (id, list) -> {
            list.remove(Integer.valueOf(keyId));
            return list.isEmpty() ? null : list;
        });
    }

    private static final class Entry {

        private final KcpAead key;
        private final int sessionIdKey;
        private final long createdAtMs;

        private Entry(KcpAead key, int sessionIdKey, long createdAtMs) {
            this.key = key;
            this.sessionIdKey = sessionIdKey;
            this.createdAtMs = createdAtMs;
        }
    }
}
