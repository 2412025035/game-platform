package com.zyd.game.engine.extension;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.zyd.game.engine.config.EngineConfigYaml;

/**
 * 扩展工厂配置：要加载哪些扩展（id + 类名），以及观察者类名。
 *
 * <p>
 * <b>为什么这个类在 {@code extension} 而不是 {@code config}</b>：它描述的是<b>扩展</b>——
 * 扩展身份唯一性与顺序语义（重复 id 启动期 fail-closed）都是扩展子系统的语义。
 * 与 {@code MessageHandlerFactoryConfig} 同一处置：{@code config} 只描述"YAML 长什么样"，
 * 各子系统把属于自己的那一段转成自己的类型。
 */
public class ExtensionFactoryConfig {

    /** 扩展观察者类名，可为 {@code null}（未配置时用默认空操作观察者）。 */
    public final String extensionObserverClassName;

    /** 扩展清单（顺序即配置顺序，id 唯一）。 */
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
     * 从 YAML 转换后的清单构建，并<b>校验 id 唯一</b>。
     *
     * <p>
     * 重复 id 一律抛 {@link IllegalStateException}（fail-closed，不静默去重）：
     * 扩展顺序即 init 顺序，重复 id 会让配置审查与运行状态对不上，宁可启动失败也不能悄悄忽略一行。
     */
    ExtensionFactoryConfig(List<ExtensionConfig> extensionConfigList, String observerClassName) {
        this.extensionObserverClassName = observerClassName;
        Set<Integer> idSet = new HashSet<>(extensionConfigList.size());
        List<ExtensionConfig> tmpList = new ArrayList<>(extensionConfigList.size());
        for (ExtensionConfig extensionConfig : extensionConfigList) {
            if (!idSet.add(extensionConfig.id)) {
                throw new IllegalStateException(
                        "<ExtensionFactoryConfig> duplicate extension id:" + extensionConfig.id
                                + " (className=" + extensionConfig.className + "); failing closed instead of silently skipping");
            }
            tmpList.add(extensionConfig);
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
