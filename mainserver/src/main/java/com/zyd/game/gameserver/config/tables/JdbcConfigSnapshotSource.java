package com.zyd.game.gameserver.config.tables;

import com.zyd.game.config.runtime.SnapshotPublisher;
import com.zyd.game.config.runtime.SnapshotZip;
import com.zyd.game.misc.configsnapshot.ConfigSnapshot;
import com.zyd.game.misc.configsnapshot.ConfigSnapshotStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/**
 * <b>从数据库取「当前生效快照」</b>：读 {@code config_snapshot} 的 Active 行 → 解包到本地缓存目录。
 *
 * <h2>为什么解包到本地磁盘，而不是直接在内存装载</h2>
 * 装载器（以及产物清单校验）以「目录 + 文件」为单位工作；把 zip 解到本地缓存目录后，
 * 校验与装载走的是与本地文件模式**完全相同**的代码路径 —— 不会出现「库模式少校验了一步」。
 *
 * <h2>缓存目录怎么选</h2>
 * 每个快照一个子目录（以 {@code snapshotId} 命名）。同一份快照重复装载会先清空再解，
 * 避免上一次残留的半份文件混进来。
 *
 * <p><b>并发</b>：只在启动链与热更入口（单线程）调用。
 */
public final class JdbcConfigSnapshotSource implements ConfigSnapshotSource {

    private final ConfigSnapshotStore store;

    private final String env;

    private final Path cacheRoot;

    private volatile String snapshotId = "";

    public JdbcConfigSnapshotSource(ConfigSnapshotStore store, String env, Path cacheRoot) {
        if (store == null) {
            throw new IllegalArgumentException("store 不能为 null");
        }
        if (env == null || env.isBlank()) {
            throw new IllegalArgumentException("环境名不能为空（-D" + ConfigTablesInitial.CONFIG_ENV_PROPERTY + "）");
        }
        this.store = store;
        this.env = env;
        this.cacheRoot = cacheRoot.toAbsolutePath().normalize();
    }

    @Override
    public Path materialize() {
        ConfigSnapshot snapshot = store.active(env).orElseThrow(() -> new IllegalStateException(
                "环境「" + env + "」在 config_snapshot 里没有生效版本。"
                        + "要么先在 GM 上传并切换生效，要么用 -D"
                        + ConfigTablesInitial.CONFIG_SOURCE_PROPERTY + "=file 走本地文件"));
        return materialize(snapshot);
    }

    @Override
    public Path materialize(String snapshotId) {
        ConfigSnapshot snapshot = store.bySnapshotId(env, snapshotId).orElseThrow(() ->
                new IllegalStateException("环境「" + env + "」里没有快照 " + snapshotId
                        + "（可能已被清理，或推给了另一个环境）"));
        return materialize(snapshot);
    }

    private Path materialize(ConfigSnapshot snapshot) {
        Path dir = cacheRoot.resolve(snapshot.snapshotId());
        SnapshotPublisher.deleteRecursively(dir);
        try {
            SnapshotZip.unpack(snapshot.content(), dir);
        } catch (IOException e) {
            throw new UncheckedIOException("解包快照失败：" + snapshot.snapshotId(), e);
        }
        this.snapshotId = snapshot.snapshotId();
        return dir;
    }

    @Override
    public String snapshotId() {
        return snapshotId;
    }
}
