package com.zyd.game.gameserver.user;

import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * <b>登录提示文案的注册表</b>：把 {@code int} 文案 id 与中文文案建立映射。
 *
 * <p><b>它怎么工作</b>：{@link UserConstTextIdHelper} 的每个 {@code int} 常量上带一个
 * {@link Language} 注解；{@link #register(Class)} 用反射扫一遍，把"常量值 → 注解里的文案"放进
 * {@link #textMap}。之后 {@link #translateToText(int)} 就能把 id 翻成人话
 * （GM 后台、日志、客户端兜底文案都用得上）。
 *
 * <p><b>为什么是"注册"而不是直接读注解</b>：注解是运行期保留的，但每次翻译都反射读一次太慢，
 * 而且注册一次之后 id 就固定了。这也是外部实现的形态（照抄，改语义没有收益）。
 *
 * <p><b>与外部实现 {@code UserConstTextIdRegister} 的差异</b>：只搬了"注解 + 注册 + 翻译"三件，
 * 其余没有。**注意**：本类目前只有 {@code UserConstTextIdHelper} 一个注册者，
 * 而它的注解类型是本类的 {@code Language} —— 如果将来某个外部模块用<b>它自己的</b>注解类型
 * 去扫我们的类，会扫不到（注解类型不同），表现是"翻译出来全是 unknown"。那种情况下要么让那个模块
 * 认这个注解，要么把文案导出成配置。
 *
 * <p><b>并发</b>：{@link ConcurrentHashMap} + 注册方法互斥（{@code ReentrantLock}，模块约定禁用
 * {@code synchronized}）；注册发生在启动期，翻译发生在运行期。
 */
public final class TextIdRegister {

    /** 标在 {@code int} 常量上：该 id 对应的中文文案。 */
    @Retention(RetentionPolicy.RUNTIME)
    public @interface Language {

        String text();
    }

    private static final Map<Integer, String> textMap = new ConcurrentHashMap<Integer, String>();

    private static final java.util.concurrent.locks.ReentrantLock registerLock =
            new java.util.concurrent.locks.ReentrantLock();

    private TextIdRegister() {
    }

    /**
     * 扫一遍 {@code clazz} 里带 {@link Language} 的 {@code int} 常量并登记。
     *
     * <p>只认 {@code static final int}（{@code field.get(null)} 要求静态；非 {@code int} 跳过）。
     * 同一 id 重复登记时<b>后登记覆盖先登记</b> —— 与外部实现一致。
     *
     * @throws IllegalStateException 反射失败（例如类初始化抛异常）
     */
    public static void register(Class<?> clazz) {
        registerLock.lock();
        try {
            for (Field field : clazz.getDeclaredFields()) {
                Language annotation = field.getAnnotation(Language.class);
                if (annotation == null || !field.getType().equals(int.class)) {
                    continue;
                }
                field.setAccessible(true);
                textMap.put((Integer) field.get(null), annotation.text());
            }
        } catch (Throwable t) {
            // 反射失败要带上类名：否则堆栈只指向 Field.get，看不出是哪个类没登记上
            throw new IllegalStateException("登记文案 id 失败：" + clazz.getName(), t);
        } finally {
            registerLock.unlock();
        }
    }

    /** 把 id 翻成文案；未登记的 id 返回 {@code "unknown"}（<b>不抛</b>：文案缺失不该让登录失败）。 */
    public static String translateToText(int id) {
        String text = textMap.get(id);
        return text == null ? "unknown" : text;
    }

    /** 已登记的 id 数（诊断/用例用）。 */
    public static int registeredCount() {
        return textMap.size();
    }
}
