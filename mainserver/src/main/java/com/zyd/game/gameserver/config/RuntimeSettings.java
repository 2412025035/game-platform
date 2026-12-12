package com.zyd.game.gameserver.config;

import java.util.Optional;
import java.util.Properties;

/**
 * 游戏服运行时配置的统一入口：<b>显式 {@code -D} 优先，其次业务 XML</b>。
 *
 * <h2>为什么需要它</h2>
 * 物品库 / 邮箱 / 互调 / 扩容落库这些开关原本只有 {@code -D...ConfigPath} 一条入口，
 * 开发时要在 IDE 里记一长串参数，且每个模块各写一次。业务 XML（{@code msConfig.xml} 的
 * {@code <KeyValueBatch>}）本来就是这个进程的配置来源（{@code NodeId} / {@code TCPSeverPort} 都在那里），
 * 所以把「可选的单值开关」也放进去，IDE 零参数即可启动；部署方仍可用 {@code -D} 覆盖。
 *
 * <h2>失败语义</h2>
 * 这里只负责<b>取原始字符串</b>：XML 缺文件 / 读不了（{@code AppConfig} 抛）时返回空，
 * 让调用方维持「不启用」的现状，而不是把「没有配置」变成启动失败。
 * 值本身的校验仍由各配置类的 {@code parse} 负责（配了就必须有效）。
 *
 * <p><b>并发</b>：只读 {@code System.getProperty} 与 {@code AppConfig} 的不可变快照，无状态。
 */
public final class RuntimeSettings {

    private RuntimeSettings() {
    }

    /**
     * 取一个 XML 配置值（{@code msConfig.xml} / {@code msWorkspaceConfig.xml} 的 {@code <KeyValueBatch>}）。
     *
     * @return 非空白时返回值；键不存在、为空、或配置文件不可读时返回空
     */
    public static Optional<String> xmlValue(String key) {
        try {
            String value = AppConfig.get(key);
            return value == null || value.isBlank() ? Optional.empty() : Optional.of(value.trim());
        } catch (RuntimeException e) {
            // 配置缺失由启动链更早的检查负责（AppConfig 自己会指名缺哪个文件），这里不抢报错。
            return Optional.empty();
        }
    }

    /**
     * 把 XML 键映射成「模块配置的 properties」形态：{@code pairs} 是
     * {@code 模块键, XML键, 模块键, XML键, ...}。
     *
     * <p>只收非空值：一个键都没配时返回空 Properties，调用方据此判定「模块未启用」。
     */
    public static Properties fromXml(String... pairs) {
        if (pairs.length % 2 != 0) {
            throw new IllegalArgumentException("pairs 必须是「模块键, XML键」成对出现：" + pairs.length);
        }
        Properties properties = new Properties();
        for (int i = 0; i < pairs.length; i += 2) {
            String moduleKey = pairs[i];
            xmlValue(pairs[i + 1]).ifPresent(value -> properties.setProperty(moduleKey, value));
        }
        return properties;
    }
}
