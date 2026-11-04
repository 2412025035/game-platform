package com.zyd.game.engine.extension;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.zyd.game.engine.config.EngineConfigYaml;
import com.zyd.game.engine.api.log.EngineLogger;

/**
 * 扩展工厂配置：要加载哪些扩展（id + 类名），以及观察者类名。
 *
 * <p>
 * <b>为什么这个类在 {@code extension} 而不是 {@code config}</b>：它描述的是<b>扩展</b>——
 * 内容与去重规则（重复 id 只留第一个并告警）都是扩展子系统的语义。
 * 与 {@code MessageHandlerFactoryConfig} 同一处置：{@code config} 只描述"YAML 长什么样"，
 * 各子系统把属于自己的那一段转成自己的类型。
 */
public class ExtensionFactoryConfig {

    /** 扩展观察者类名，可为 {@code null}（未配置时用默认空操作观察者）。 */
    public final String extensionObserverClassName;

    /** 去重后的扩展清单（顺序保持配置顺序）。 */
    public final List<ExtensionConfig> extensionConfigList;

    /**
     * 从 YAML 配置构建。
     *
     * @param yamlConfig YAML 里的 {@code extensionFactory} 段落，可为 {@code null}
     */
    public static ExtensionFactoryConfig fromYaml(EngineConfigYaml.ExtensionFactoryConfigYaml yamlConfig) {
        if (yamlConfig == null) {
            return new ExtensionFactoryConfig(new ArrayList<ExtensionConfig>(0), null);
        }
        String observerClassName = yamlConfig.getObserver() != null ? yamlConfig.getObserver().getClassName() : null;
        List<ExtensionConfig> list = new ArrayList<ExtensionConfig>();
        if (yamlConfig.getExtensions() != null) {
            for (EngineConfigYaml.ExtensionFactoryConfigYaml.ExtensionItem item : yamlConfig.getExtensions()) {
                list.add(new ExtensionConfig(item.getId(), item.getClassName()));
            }
        }
        return new ExtensionFactoryConfig(list, observerClassName);
    }

    /**
     * 从 YAML 转换后的清单构建，并<b>按 id 去重</b>。
     *
     * <p>
     * 去重是<b>静默保留第一个 + 告警</b>（不是抛异常）：配置里 id 重复时服务器照常起来，
     * 只有日志里有一行 {@code extension id:{} already exist} —— 改配置时留意它。
     */
    ExtensionFactoryConfig(List<ExtensionConfig> extensionConfigList, String observerClassName) {
        this.extensionObserverClassName = observerClassName;
        Set<Integer> idSet = new HashSet<>(extensionConfigList.size());
        List<ExtensionConfig> tmpList = new ArrayList<>(extensionConfigList.size());
        for (ExtensionConfig extensionConfig : extensionConfigList) {
            if (idSet.contains(extensionConfig.id)) {
                EngineLogger.defaultLog.warn("<ExtensionFactoryConfig> extension id:{} already exist!", extensionConfig.id);
            } else {
                idSet.add(extensionConfig.id);
                tmpList.add(extensionConfig);
            }
        }
        this.extensionConfigList = tmpList;
    }

    /** 一个扩展的配置：id 与实现类名。 */
    public static class ExtensionConfig {
        public final int id;
        public final String className;

        public ExtensionConfig(int id, String className) {
            this.id = id;
            this.className = className;
        }
    }
}
