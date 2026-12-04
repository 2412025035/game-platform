package com.zyd.game.engine.util;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.Constructor;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.introspector.PropertyUtils;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * YAML 配置的加载、按键合并与绑定工具。
 * <p>
 * <b>为什么是"文档级合并"而不是"逐字段合并"</b>：
 * 早期实现是先把两份 YAML 各绑成一个 POJO，再逐字段判断"这个值是不是等于代码默认值"来推断
 * "有没有配过"（例如 {@code src.getTcpServerPort() != 61234}）。那样有两个必然的后果：
 * <ul>
 *   <li><b>显式配成默认值会被当成没配</b> —— 把端口写回 61234 反而会被工作区配置覆盖；</li>
 *   <li><b>每加一个字段都要手写一行合并代码</b>，漏写就是静默失效（新字段永远取不到工作区的值）。</li>
 * </ul>
 * 改成"先合并成 Map、再一次性绑定"之后，覆盖语义变成唯一一句话：
 * <b>只有 override 里出现过的键才覆盖 base</b>，且新增字段自动获得正确行为。
 */
public class YamlHelper {

    private YamlHelper() {
    }

    /** 类路径前缀：{@code classpath:mainserver-config/engine.yaml} 表示从 jar/classes 里读。 */
    public static final String CLASSPATH_PREFIX = "classpath:";

    /**
     * 读取 YAML 为嵌套 {@code Map}。
     * <p>
     * <b>失败语义（刻意区分两种情况）</b>：
     * <ul>
     *   <li>文件不存在 → 返回 {@code null}，表示"这一层没有配置"，由调用方回退到默认值；</li>
     *   <li>文件存在但读不出来（语法错误 / 根节点不是映射）→ <b>抛异常</b>。
     *       早期实现把两者都吞成 {@code null}，于是"配置文件写错"与"没写配置文件"在行为上完全一样 ——
     *       服务带着全默认值起来，而排查方向会被引到"代码没生效"上。</li>
     * </ul>
     *
     * <p><b>类路径（2026-12-03 加）</b>：路径以 {@link #CLASSPATH_PREFIX} 开头时从
     * classloader 读，而不是文件系统。用途是把「开发默认配置」放进模块自己的
     * {@code src/main/resources}，让零参数启动也能读到，同时保留部署方用
     * {@code -D...configPath} 指向外部目录的覆盖能力（显式属性优先，见
     * {@code ServerLauncher#applyBundledConfigDefaults()}）。
     * 资源不存在与文件不存在同义（返回 {@code null}），资源存在但解析失败仍抛。
     *
     * @return 解析出的键值；文件/资源不存在时返回 {@code null}（空文件返回空 Map）
     */
    public static Map<String, Object> loadYamlMap(String filePath) {
        if (filePath != null && filePath.startsWith(CLASSPATH_PREFIX)) {
            return loadYamlMapFromClasspath(filePath.substring(CLASSPATH_PREFIX.length()), filePath);
        }
        File file = new File(filePath);
        if (!file.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(file)) {
            return parse(in, filePath);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load yaml config: " + filePath, e);
        }
    }

    /**
     * 从 classloader 读一个 YAML 资源；资源不存在返回 {@code null}。
     *
     * <p>先取线程上下文 classloader，再退回本类的 classloader —— 容器/代理环境里两者可能不同，
     * 而"配置在应用自己的 jar 里"这件事只对上下文 classloader 成立的情况并不少见。
     */
    private static Map<String, Object> loadYamlMapFromClasspath(String resource, String displayPath) {
        String name = resource.startsWith("/") ? resource.substring(1) : resource;
        ClassLoader contextLoader = Thread.currentThread().getContextClassLoader();
        InputStream in = contextLoader == null ? null : contextLoader.getResourceAsStream(name);
        if (in == null) {
            ClassLoader ownLoader = YamlHelper.class.getClassLoader();
            in = ownLoader == null ? null : ownLoader.getResourceAsStream(name);
        }
        if (in == null) {
            return null;
        }
        try (InputStream stream = in) {
            return parse(stream, displayPath);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to load yaml config: " + displayPath, e);
        }
    }

    /** 统一的 YAML 解析入口：SafeConstructor + 根节点必须是映射。 */
    private static Map<String, Object> parse(InputStream in, String displayPath) throws Exception {
        // 用 SafeConstructor 而不是默认的 Constructor：默认构造器会按 YAML 里的 !!java.* 标签
        // 实例化任意类型（snakeyaml 的 CVE-2022-1471 那一类问题）。这里只需要 map/标量，
        // 用 SafeConstructor 既能满足需求，又把"配置文件被替换成恶意内容"这条路的危害压到最小。
        Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(in);
        if (loaded == null) {
            return new LinkedHashMap<>();
        }
        if (!(loaded instanceof Map)) {
            throw new IllegalStateException("yaml root must be a mapping: " + displayPath);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> map = (Map<String, Object>) loaded;
        return map;
    }

    /**
     * 深度合并两份键值：<b>只有 override 中出现的键才覆盖 base</b>；两侧同为 Map 时递归合并。
     * <p>
     * 判定依据是"键是否出现"，不是"值是否等于默认值" —— 这正是修掉"显式配成默认值被当成没配"的关键。
     *
     * @param base     基础配置（engine.yaml），可为 {@code null}
     * @param override 覆盖配置（workspace.yaml），可为 {@code null}
     * @return 合并结果；两侧都为 {@code null} 时返回空 Map（调用方会得到全默认值）
     */
    public static Map<String, Object> deepMerge(Map<String, Object> base, Map<String, Object> override) {
        if (base == null || base.isEmpty()) {
            return override == null ? new LinkedHashMap<>() : override;
        }
        if (override == null || override.isEmpty()) {
            return base;
        }
        Map<String, Object> merged = new LinkedHashMap<>(base);
        for (Map.Entry<String, Object> entry : override.entrySet()) {
            Object baseValue = merged.get(entry.getKey());
            Object overrideValue = entry.getValue();
            if (baseValue instanceof Map && overrideValue instanceof Map) {
                merged.put(entry.getKey(), deepMerge(asMap(baseValue), asMap(overrideValue)));
            } else {
                merged.put(entry.getKey(), overrideValue);
            }
        }
        return merged;
    }

    /**
     * 把键值绑定为配置 POJO。
     * <p>
     * <b>未知键一律启动失败</b>（2026-10-26 由"告警"改成"失败"，用户拍板：不再考虑旧部署的兼容）：
     * 配置里出现 POJO 上没有的键，只有两种可能 —— <b>拼错了</b>，或者<b>放错了位置/组件</b>。
     * 两种都是配置错误，而"告警"在真实部署里等价于没有：日志淹没之后，
     * 症状是"改了配置没反应"，排查方向会被引到"代码没生效"上。
     * <p>
     * 与 actor 侧口径一致：{@code ActorRuntimeConfigParser} 对未知节点/属性也是启动失败，
     * 并给出该层的合法名清单。这里给出的同样是"该层合法键"，不做模糊匹配 ——
     * 合法键清单本身就是最好的提示，而模糊匹配在嵌套层容易指错方向。
     * <p>
     * 报错里带<b>完整路径</b>（{@code transportEngines[0].tls.certFiel}），
     * 否则在 5 个配置文件 + 嵌套结构里定位不到是哪一行。
     *
     * @throws IllegalStateException 出现任何不会被读取的键时抛出（列出路径与该层合法键）
     */
    public static <T> T bind(Map<String, Object> values, Class<T> clazz) {
        failOnUnknownKeys(values, clazz);
        if (values == null || values.isEmpty()) {
            return newInstance(clazz);
        }
        LoaderOptions options = new LoaderOptions();
        Constructor constructor = new Constructor(clazz, options);
        PropertyUtils propertyUtils = new PropertyUtils();
        propertyUtils.setSkipMissingProperties(true);
        constructor.setPropertyUtils(propertyUtils);
        // 先把合并结果序列化回 YAML 文本再绑定：SnakeYAML 只提供"从流绑定"的公开入口，
        // 而这里的输入是已经合并好的 Map。启动期一次往返，代价可忽略。
        String dumped = new Yaml().dump(values);
        return new Yaml(constructor).loadAs(dumped, clazz);
    }

    /**
     * 校验"配置里出现的每个键都有人读"，有未知键就抛异常（<b>逐层递归</b>）。
     * <p>
     * <b>为什么要递归</b>：只比顶层 {@code values.keySet()} 的话，<b>嵌套键拼错一个字都查不出来</b>。
     * 实例：{@code transportEngines[0].port} 写成 {@code prot} —— 而 {@code port} 是
     * {@code Integer}（漏写 = 配置错误、显式 0 = 让 OS 分配临时端口），静默取默认值的后果是
     * "服务端起在客户端连不上的端口"；{@code transportEngines[0].tls.certFile} 写成
     * {@code certFiel} 则让"配了证书"与"没配"在绑定结果上无法区分。
     * <p>
     * <b>不递归的情形</b>：字段声明类型是 {@code Map}（键由用户定义，不是配置项）、
     * 或值的形状与声明类型对不上（标量 / 列表元素不是映射）。
     */
    private static void failOnUnknownKeys(Map<String, Object> values, Class<?> clazz) {
        Map<String, Set<String>> unknown = unknownKeys(values, clazz);
        if (unknown.isEmpty()) {
            return;
        }
        StringBuilder message = new StringBuilder();
        message.append("<YamlHelper> ").append(unknown.size())
                .append(" 个配置键不会被 ").append(clazz.getSimpleName())
                .append(" 读取，引擎拒绝启动（拼错的请修正；放错文件的请挪到拥有它的那个文件）。")
                .append(" 每个键后面是该层的合法键：");
        for (Map.Entry<String, Set<String>> entry : unknown.entrySet()) {
            message.append("\n  ").append(entry.getKey()).append("  合法键=").append(entry.getValue());
        }
        throw new IllegalStateException(message.toString());
    }

    /**
     * 递归收集"配了但没有对应字段"的键，返回 <b>路径 → 该层合法键</b>。
     * <p>
     * 抽成纯函数是为了<b>能被用例直接断言</b>：本仓库测试树没有日志捕获设施
     * （{@code slf4j-simple} 在初始化时就抓住了 {@code System.err}，事后换流无效），
     * 所以"会不会失败"只能通过返回值/异常验证。
     *
     * @param values 解析出的原始映射（未绑定）
     * @param clazz  期望绑定到的类型
     * @return 未知键的完整路径 → 同层合法键；没有时返回空映射
     */
    static Map<String, Set<String>> unknownKeys(Map<String, Object> values, Class<?> clazz) {
        Map<String, Set<String>> out = new TreeMap<>();
        collectUnknownKeys(values, clazz, "", out);
        return out;
    }

    private static void collectUnknownKeys(Map<?, ?> values, Class<?> clazz, String path,
                                           Map<String, Set<String>> out) {
        if (values == null || values.isEmpty() || clazz == null) {
            return;
        }
        Map<String, Field> fields = configFields(clazz);
        for (Map.Entry<?, ?> entry : values.entrySet()) {
            String key = String.valueOf(entry.getKey());
            Field field = fields.get(key);
            if (field == null) {
                out.put(path + key, new TreeSet<>(fields.keySet()));
                continue;
            }
            collectFromValue(entry.getValue(), field.getGenericType(), path + key, out);
        }
    }

    /**
     * 按值的形状下钻：映射 → 对应类型；列表 → 逐元素（元素类型取<b>泛型实参</b>）。
     * <p>
     * 必须用 {@link Field#getGenericType()} 而不是 {@link Field#getType()}：后者对
     * {@code List<TransportEngineConfigYaml>} 只给出 {@code java.util.List}，
     * 拿不到元素类型，于是 {@code transportEngines[0].prot} 这类笔误还是查不出来。
     */
    private static void collectFromValue(Object value, java.lang.reflect.Type declaredType,
                                         String path, Map<String, Set<String>> out) {
        if (value instanceof Map) {
            // Map 字段的键由用户定义，不是配置项 —— 不去猜它的形状。
            if (Map.class.isAssignableFrom(rawClass(declaredType))) {
                return;
            }
            collectUnknownKeys((Map<?, ?>) value, rawClass(declaredType), path + ".", out);
            return;
        }
        if (value instanceof java.util.List) {
            Class<?> elementType = listElementType(declaredType);
            if (elementType == null) {
                return;
            }
            int index = 0;
            for (Object element : (java.util.List<?>) value) {
                if (element instanceof Map) {
                    collectUnknownKeys((Map<?, ?>) element, elementType, path + "[" + index + "].", out);
                }
                index++;
            }
        }
    }

    /** {@code List<X>} 的 {@code X}；不是参数化列表时返回 {@code null}（无从判断，宁可不报）。 */
    private static Class<?> listElementType(java.lang.reflect.Type declaredType) {
        if (!(declaredType instanceof java.lang.reflect.ParameterizedType parameterized)) {
            return null;
        }
        if (parameterized.getRawType() != java.util.List.class) {
            return null;
        }
        java.lang.reflect.Type arg = parameterized.getActualTypeArguments()[0];
        return arg instanceof Class<?> argClass ? argClass : null;
    }

    private static Class<?> rawClass(java.lang.reflect.Type type) {
        if (type instanceof Class<?> clazz) {
            return clazz;
        }
        if (type instanceof java.lang.reflect.ParameterizedType parameterized) {
            return rawClass(parameterized.getRawType());
        }
        return null;
    }

    /** 可配置字段名 → 字段；静态与合成字段不是配置项。 */
    private static Map<String, Field> configFields(Class<?> clazz) {
        Map<String, Field> fields = new LinkedHashMap<>();
        for (Field field : clazz.getDeclaredFields()) {
            if (!field.isSynthetic() && !Modifier.isStatic(field.getModifiers())) {
                fields.put(field.getName(), field);
            }
        }
        return fields;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static <T> T newInstance(Class<T> clazz) {
        try {
            return clazz.getDeclaredConstructor().newInstance();
        } catch (Exception e) {
            throw new IllegalStateException("config class needs a no-arg constructor: " + clazz.getName(), e);
        }
    }
}