package com.zyd.game.gameserver.config.tables;

import java.nio.file.Path;

/**
 * <b>「当前生效快照」的来源</b>：把库里（或别处）的那一份落到本地目录，交给装载器。
 *
 * <h2>为什么单独抽象</h2>
 * 启动链默认从库读（{@code -Dcom.zyd.game.configSource=db}），但装载器本身不关心来源是库、
 * 文件还是别的东西 —— 它只需要一个「含 manifest.jsonl 的目录」。抽出来之后，
 * 「从库读」的逻辑可以用假实现单测，不需要本地有 MySQL。
 *
 * <p><b>并发</b>：只在启动链与热更入口（单线程）调用。
 */
public interface ConfigSnapshotSource {

    /**
     * 把当前生效快照落到本地目录，返回该目录。
     *
     * @return 含 {@code manifest.jsonl} 的目录
     * @throws IllegalStateException 没有生效快照 / 库连不上（消息要指名缺什么）
     */
    Path materialize();

    /** 当前快照标识（64 位十六进制；日志与应答用）。 */
    String snapshotId();

    /**
     * 把<b>指定的</b>快照落到本地目录（热更按 id 拉取时用）。
     *
     * <p>默认不支持：文件模式没有「按 id 取」的语义，调用方应改用目录热更（{@code reload_tables}）。
     *
     * @param snapshotId 清单哈希
     * @return 含 {@code manifest.jsonl} 的目录
     */
    default Path materialize(String snapshotId) {
        throw new UnsupportedOperationException(
                "当前配置来源不支持按 snapshotId 拉取（文件模式请用 reload_tables <目录>）");
    }
}
