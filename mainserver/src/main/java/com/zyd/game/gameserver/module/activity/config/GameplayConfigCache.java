package com.zyd.game.gameserver.module.activity.config;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.locks.ReentrantLock;

import com.zyd.game.misc.gameplayconfig.GameplayConfigStore;
import com.zyd.game.misc.gameplayconfig.GameplayConfigVersion;

/**
 * <b>玩法配置的进程内版本缓存</b>：只缓存「每族的当前版本」，内容按需读库。
 *
 * <h2>为什么缓存版本、不缓存内容</h2>
 * 版本是一张小表（每族一行），一次 {@code SELECT} 就能整体换掉；内容可能很大，
 * 而且<b>我们不知道哪些族真的会被用到</b>。把内容也缓存进来，代价是每次刷新要把所有族读一遍，
 * 而收益只在「有人真的读」时才出现 —— 那是消费方的决定，不是本类的。
 * 内容读取走 {@link #content(String)}，它按<b>版本号</b>去库取：
 * 旧版本的行不会被删（见 {@code db/schema/11-platform_config.schema.sql}），所以读到的永远是那个版本的完整内容。
 *
 * <h2>为什么它和两个配置缓存分开</h2>
 * 那两张表的列由既有迁移链维护、本工程只读，失败时的处置是「保留旧快照继续服务」；
 * 玩法配置是 game-platform 自己的表，**没配库时它根本不存在**（默认不启用）。
 * 混在一起会让「未启用」和「刷新失败」看起来是同一件事。
 * （2026-11-30 起这两类缓存分属 {@code config} 与活动模块，各自持有自己的锁与刷新周期 ——
 * 所以本类的锁只串行化它自己的刷新，不再与真配置共用。）
 *
 * <h2>失败语义</h2>
 * 刷新失败<b>不换快照</b>（保留上一版继续服务，与 {@code misc.config} 一致），
 * 但计数与最近一次原因必须留下 —— 否则 {@code reload_config} 的「刷新成功」会骗人。
 *
 * <h2>并发</h2>
 * 刷新由 {@link ReentrantLock} 串行化（只串行化本类自己的刷新），
 * 读路径无锁（{@code volatile} 快照）。本模块禁用 {@code synchronized}（JDK 21/26 一致）。
 */
public final class GameplayConfigCache {

    private final GameplayConfigStore store;

    private final ReentrantLock lock = new ReentrantLock();

    private volatile Map<String, GameplayConfigVersion> versions = Map.of();

    private volatile long reloadCount;

    private volatile long reloadFailureCount;

    private volatile String lastFailure = "";

    private volatile long lastReloadFinishedAtMs;

    public GameplayConfigCache(GameplayConfigStore store) {
        this.store = store;
    }

    /**
     * 重读全部族的当前版本并整体换快照。
     *
     * @return 本次读到的族数
     * @throws RuntimeException 读库失败（快照保持上一版；计数与原因已记录）
     */
    public int reload() {
        lock.lock();
        try {
            List<GameplayConfigVersion> loaded = store.versions();
            Map<String, GameplayConfigVersion> next = new LinkedHashMap<String, GameplayConfigVersion>(loaded.size() * 2);
            for (GameplayConfigVersion version : loaded) {
                next.put(version.family(), version);
            }
            versions = Collections.unmodifiableMap(next);
            reloadCount++;
            lastReloadFinishedAtMs = System.currentTimeMillis();
            return next.size();
        } catch (RuntimeException e) {
            reloadFailureCount++;
            lastFailure = String.valueOf(e.getMessage());
            lastReloadFinishedAtMs = System.currentTimeMillis();
            throw e;
        } finally {
            lock.unlock();
        }
    }

    /** 所有族的当前版本（按族名升序，不可变）。 */
    public Map<String, GameplayConfigVersion> versions() {
        return versions;
    }

    /**
     * 某一族的当前版本。
     *
     * @return 缓存里没有这一族时为空（「没发布过」与「缓存还没刷」都会是空 ——
     *         要区分请看 {@link #status()} 的轮数）
     */
    public Optional<GameplayConfigVersion> version(String family) {
        return Optional.ofNullable(versions.get(family));
    }

    /**
     * 取某一族当前版本的内容（<b>直读库</b>，不进缓存）。
     *
     * <p><b>为什么先取版本再按版本读</b>：两次读之间可能正好有一次发布；
     * 按版本号读能保证拿到的是<b>那一版</b>的完整内容，而不是「新版本的部分行」。
     *
     * <p><b>要「内容 + 它属于哪个版本」时用 {@link #snapshot(String)}</b>：本方法只回内容，
     * 调用方若自己另取一次版本，两次之间发布一次就会把新内容标成旧版本号 ——
     * 客户端按版本号缓存，标错就等于「永远不再拉」。
     */
    public Map<String, String> content(String family) {
        Optional<GameplayConfigVersion> current = version(family);
        if (current.isEmpty() || !current.get().published()) {
            return Map.of();
        }
        return store.content(family, current.get().version());
    }

    /**
     * 一族的「版本 + 该版本的完整内容」，<b>两者一定对得上</b>。
     *
     * <p><b>为什么单独出这个方法</b>：下发内容时必须同时告诉客户端「这是哪一版」。
     * 先 {@link #version(String)} 再 {@link #content(String)} 是两次独立读取，
     * 中间若正好有一次发布，就会把<b>新内容标成旧版本号</b> —— 客户端按版本号缓存，
     * 标错的表现是「它以为自己是最新的，永远不再拉」，而服务端日志一切正常。
     *
     * <p>读的仍是<b>当前</b>版本（不是某一时刻的快照事务）：本方法只保证
     * 「返回的 entries 就是返回的 version 那一版的内容」，不保证「这一版在返回时仍是最新」。
     *
     * @return 未发布过（version = 0）或缓存里没有这一族时为空
     */
    public Optional<ContentSnapshot> snapshot(String family) {
        Optional<GameplayConfigVersion> current = version(family);
        if (current.isEmpty() || !current.get().published()) {
            return Optional.empty();
        }
        long version = current.get().version();
        return Optional.of(new ContentSnapshot(version, store.content(family, version)));
    }

    /** 一族的版本与<b>该版本</b>的内容。不可变。 */
    public record ContentSnapshot(long version, Map<String, String> entries) {

        public ContentSnapshot {
            entries = entries == null ? Map.of() : Map.copyOf(entries);
        }
    }

    /** 刷新轮数（失败也计数）。 */
    public long reloadCount() {
        return reloadCount;
    }

    /** 刷新失败次数。 */
    public long reloadFailureCount() {
        return reloadFailureCount;
    }

    /** 最近一次失败原因；从未失败过是空串。 */
    public String lastFailure() {
        return lastFailure;
    }

    /** 最近一次刷新结束时刻（epoch 毫秒）；从未刷新是 0。 */
    public long lastReloadFinishedAtMs() {
        return lastReloadFinishedAtMs;
    }

    /** 一行状态（GM 的 {@code print_info} / {@code reload_config} 应答用）。 */
    public String status() {
        StringBuilder text = new StringBuilder(96);
        text.append("families=").append(versions.size())
                .append(" rounds=").append(reloadCount)
                .append(" failures=").append(reloadFailureCount)
                .append(" lastFinishedAtMS=").append(lastReloadFinishedAtMs);
        if (!lastFailure.isEmpty()) {
            text.append(" lastFailure=").append(lastFailure);
        }
        return text.toString();
    }
}
