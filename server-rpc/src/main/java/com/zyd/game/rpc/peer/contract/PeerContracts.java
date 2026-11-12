package com.zyd.game.rpc.peer.contract;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * <b>契约接口的校验与命名</b>：把「接口 + 注解」变成「操作名表」。
 *
 * <p><b>为什么校验放在这里、而且要抛</b>：契约是<b>两侧共享</b>的代码，一旦它有问题，
 * 两侧都会编译通过、运行期才会暴露 —— 而暴露的形态往往只是「对端回 UNSUPPORTED」。
 * 所以在绑定时就把不合法的地方指出来（消息里带接口全名与方法名）：
 * <ul>
 *   <li>不是接口 / 没标 {@link PeerContract} / 前缀为空 —— 不知道怎么命名，也就没法通信；</li>
 *   <li><b>重载</b>：操作名 = {@code 前缀 + 方法名}，两个同名方法会撞成一个名字，其中一个永远调不到；</li>
 *   <li><b>静态方法</b>：它不在实例上，没有「被调用的对象」，把它当远程方法只会让人以为能调；</li>
 *   <li><b>default 方法</b>：有本地实现，永远走不到网络 —— 留它在接口里会让人以为它也被远程执行了。</li>
 * </ul>
 *
 * <p><b>并发</b>：只读反射结果，无状态。
 */
public final class PeerContracts {

    private PeerContracts() {
    }

    /**
     * 取契约的操作名前缀。
     *
     * @throws IllegalArgumentException 不是接口，或没标 {@link PeerContract}，或前缀为空
     */
    public static String prefixOf(Class<?> contract) {
        if (contract == null) {
            throw new IllegalArgumentException("契约不能为空");
        }
        if (!contract.isInterface()) {
            throw new IllegalArgumentException("契约必须是接口：" + contract.getName()
                    + "（接口是协议；实现是两侧各自的事）");
        }
        PeerContract annotation = contract.getAnnotation(PeerContract.class);
        if (annotation == null) {
            throw new IllegalArgumentException("契约接口没有标 @PeerContract：" + contract.getName()
                    + "（操作名前缀进线格式，不能靠包名/类名推导）");
        }
        if (annotation.value() == null || annotation.value().isBlank()) {
            throw new IllegalArgumentException("契约的前缀为空：" + contract.getName());
        }
        return annotation.value();
    }

    /**
     * 方法名 → 方法（按名字排序，保证操作表顺序稳定）。
     *
     * @throws IllegalArgumentException 有重载 / 静态方法 / default 方法（理由见类注释）
     */
    public static Map<String, Method> methodsOf(Class<?> contract) {
        prefixOf(contract);
        // TreeMap 而不是 LinkedHashMap：getDeclaredMethods() 的顺序是 JVM 实现细节（实测与声明顺序不同），
        // 而操作表的顺序会出现在诊断输出与日志里 —— 让它稳定可比较，diff 才有意义。
        Map<String, Method> methods = new TreeMap<>();
        for (Method method : contract.getDeclaredMethods()) {
            if (method.isSynthetic() || method.isBridge()) {
                continue;
            }
            if (Modifier.isStatic(method.getModifiers())) {
                throw new IllegalArgumentException("契约里不能有静态方法：" + contract.getName() + "#"
                        + method.getName() + "（它没有「被调用的对象」，把它当远程方法只会误导）");
            }
            if (method.isDefault()) {
                throw new IllegalArgumentException("契约里不能有 default 方法：" + contract.getName() + "#"
                        + method.getName() + "（它有本地实现，永远走不到网络，留在这里会让人以为它被远程执行了）");
            }
            Method previous = methods.putIfAbsent(method.getName(), method);
            if (previous != null) {
                throw new IllegalArgumentException("契约里有重载方法：" + contract.getName() + "#"
                        + method.getName() + "（操作名 = 前缀 + 方法名，两个同名方法会撞成一个名字，"
                        + "其中一个永远调不到）");
            }
        }
        if (methods.isEmpty()) {
            throw new IllegalArgumentException("契约里一个方法都没有：" + contract.getName());
        }
        return Collections.unmodifiableMap(methods);
    }

    /** 一个方法对应的操作名：{@code 前缀 + "." + 方法名}。 */
    public static String operationOf(Class<?> contract, Method method) {
        return prefixOf(contract) + "." + method.getName();
    }

    /**
     * 按方法名取操作名（写显式 stub 时用；方法名拼错会立刻抛，而不是发一个对端不认识的请求）。
     *
     * @throws IllegalArgumentException 契约里没有这个方法
     */
    public static String operationOf(Class<?> contract, String methodName) {
        if (!methodsOf(contract).containsKey(methodName)) {
            throw new IllegalArgumentException("契约里没有方法「" + methodName + "」：" + contract.getName()
                    + "（已知：" + methodsOf(contract).keySet() + "）");
        }
        return prefixOf(contract) + "." + methodName;
    }

    /**
     * 校验「方法名 → codec」与契约<b>完全一致</b>（缺一个、多一个都抛）。
     *
     * <p>缺 codec 的方法永远调不通；多出来的 codec 通常是方法名拼错，而它对应的真实方法会静默走不到
     * —— 两种都要在启动 / 创建时报出来，而不是等联调。
     */
    public static void requireCodecs(Class<?> contract, Map<String, Method> methods,
                                     Map<String, PeerMethodCodec> codecs) {
        for (String name : methods.keySet()) {
            if (!codecs.containsKey(name)) {
                throw new IllegalArgumentException("契约方法缺少 codec：" + contract.getName() + "#" + name
                        + "（没有 codec 的方法永远调不通，所以在这里就拒绝）");
            }
        }
        for (String name : codecs.keySet()) {
            if (!methods.containsKey(name)) {
                throw new IllegalArgumentException("codec 对应的契约方法不存在：" + contract.getName() + "#" + name
                        + "（方法名拼错了？它对应的真实方法会静默走不到）");
            }
        }
    }
}
