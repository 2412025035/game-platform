package com.zyd.game.gameserver.risk;

import java.lang.reflect.Method;
import java.util.EnumSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import com.zyd.game.engine.api.extension.request.pb.ListenCmdPbRequest;
import com.zyd.game.risk.CommandClass;
import com.zyd.game.risk.CommandType;
import com.zyd.game.risk.Feature;

/**
 * <b>指令分类登记表</b>：启动期扫描监听器类/方法，把 {@code cmd → 分类} 记下来。
 *
 * <h2>解析顺序：方法级 &gt; 类级 &gt; 未分类</h2>
 * 类上的 {@link CommandClass} 是本类所有指令的默认值，方法上的覆盖它。
 * 因此绝大多数监听器只需要在类上写一行，个别语义不同的方法再写例外。
 *
 * <h2>为什么运行期只查表</h2>
 * 分发路径上只做一次 {@link ConcurrentHashMap#get}，没有反射、没有注解解析。
 * 扫描只在启动期发生。
 *
 * <h2>未分类的指令</h2>
 * {@link #typeOf(String)} 返回空，守卫按放行处理（fail-open）。
 * 「有没有漏标」由用例 {@code CommandClassificationCoverageTest} 按类检查，而不是线上拦截。
 */
public final class RiskCommandRegistry {

    /** 一条指令的分类结果。 */
    public record Classification(CommandType type, Set<Feature> features, String[] tags) {
        static Classification of(CommandClass annotation) {
            Set<Feature> features = annotation.features().length == 0
                    ? EnumSet.noneOf(Feature.class)
                    : EnumSet.copyOf(java.util.Arrays.asList(annotation.features()));
            return new Classification(annotation.value(), features, annotation.tags());
        }
    }

    private final Map<String, Classification> byCmd = new ConcurrentHashMap<>();

    /**
     * 扫描一个监听器实例上所有 {@code @ListenCmdPbRequest} 方法。
     *
     * <p>类级注解先读，方法级注解覆盖；两者都没有则该指令不入表。
     *
     * @param listeners 通过 {@code ExtensionManager#addListeners} 注册的实例
     */
    public void register(Object listeners) {
        if (listeners == null) {
            return;
        }
        for (Class<?> clazz = listeners.getClass(); clazz != null && clazz != Object.class;
                clazz = clazz.getSuperclass()) {
            CommandClass classLevel = clazz.getAnnotation(CommandClass.class);
            for (Method method : clazz.getDeclaredMethods()) {
                ListenCmdPbRequest listen = method.getAnnotation(ListenCmdPbRequest.class);
                if (listen == null) {
                    continue;
                }
                CommandClass effective = method.getAnnotation(CommandClass.class);
                if (effective == null) {
                    effective = classLevel;
                }
                if (effective == null) {
                    continue;
                }
                byCmd.put(listen.value(), Classification.of(effective));
            }
        }
    }

    /** 指令的粗分类；未登记返回空。 */
    public Optional<CommandType> typeOf(String cmd) {
        Classification classification = byCmd.get(cmd);
        return classification == null ? Optional.empty() : Optional.of(classification.type());
    }

    /** 指令的完整分类；未登记返回空。 */
    public Optional<Classification> classificationOf(String cmd) {
        return Optional.ofNullable(byCmd.get(cmd));
    }

    /** 指令的细标签；未登记返回空数组。 */
    public String[] tagsOf(String cmd) {
        Classification classification = byCmd.get(cmd);
        return classification == null ? new String[0] : classification.tags();
    }

    /** 已登记的指令数（用例与运维排查用）。 */
    public int size() {
        return byCmd.size();
    }
}
