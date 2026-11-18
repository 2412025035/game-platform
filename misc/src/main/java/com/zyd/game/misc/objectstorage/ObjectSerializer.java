package com.zyd.game.misc.objectstorage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.ObjectStreamClass;

/**
 * <b>对象 ↔ 字节</b>：JDK 序列化，无可变状态。
 *
 * <h2>为什么是 JDK 序列化而不是 JSON</h2>
 * 存进去的是「业务对象」而不是「协议」：它可能有继承、有 {@code transient}、有集合与 Map。
 * JDK 序列化不需要为每个类写映射，代价是<b>字节与类结构绑定</b>（见下）。
 * JSON 的好处是跨语言、可肉眼读，但那正是「协议」该用的东西 —— 这里不是协议。
 *
 * <h2>兼容性红线（踩过就知道多贵）</h2>
 * 反序列化按 {@code serialVersionUID} 匹配类版本：
 * <ul>
 *   <li>显式声明 {@code serialVersionUID} 的类：<b>加字段</b>兼容（新字段读成默认值），
 *       <b>改字段类型 / 删字段</b>会抛 {@link java.io.InvalidClassException}；</li>
 *   <li>没声明的类：编译器按结构算出一个 UID，<b>任何字段改动都会变</b>，老数据立刻读不回来。</li>
 * </ul>
 * 所以：要存进对象存储的类，<b>必须显式写 {@code serialVersionUID}</b>，且把字段变更当表结构变更对待。
 *
 * <h2>安全</h2>
 * 反序列化任意字节等于「按对方给的类图执行代码」，所以<b>只读本进程自己写进去的数据</b>。
 * 不要用它接收外部输入（那份数据走协议层，不走这里）。
 *
 * <p><b>并发</b>：无状态，可共享。
 */
public final class ObjectSerializer {

    /** 全局唯一实例（无状态，共享安全）。 */
    public static final ObjectSerializer INSTANCE = new ObjectSerializer();

    private ObjectSerializer() {
    }

    /**
     * 序列化；{@code null} 原样返回 {@code null}（调用方据此把列写成 NULL，与「空对象」区分开）。
     *
     * @throws IllegalStateException 对象不可序列化（没有实现 {@link java.io.Serializable}）
     */
    public byte[] serialize(Object object) {
        if (object == null) {
            return null;
        }
        try (ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
             ObjectOutputStream out = new ObjectOutputStream(bytes)) {
            out.writeObject(object);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("<ObjectSerializer> 对象不可序列化："
                    + object.getClass().getName() + "（要存的类必须实现 java.io.Serializable）", e);
        }
    }

    /**
     * 反序列化；{@code null} / 空数组返回 {@code null}。
     *
     * <p><b>类加载用本类的 classloader</b>（而不是线程上下文）：存进去的类都在本模块里，
     * 用 TCCL 在「线程上下文被换成别的 loader」的场景下会解析不到，报
     * {@code ClassNotFoundException} —— 那种失败看起来像「数据坏了」，实际是 loader 选错。
     *
     * @throws IllegalStateException 字节不是合法序列化数据，或类版本不兼容
     */
    public Object deserialize(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            return null;
        }
        try (ObjectInputStream in = new ContextClassLoaderInputStream(
                new ByteArrayInputStream(bytes), ObjectSerializer.class.getClassLoader())) {
            return in.readObject();
        } catch (IOException | ClassNotFoundException e) {
            throw new IllegalStateException("<ObjectSerializer> 反序列化失败（数据损坏或类版本不兼容）："
                    + "bytes=" + bytes.length, e);
        }
    }

    /** 让 {@code ObjectInputStream} 用指定的 loader 解析类，而不是线程上下文 loader。 */
    private static final class ContextClassLoaderInputStream extends ObjectInputStream {

        private final ClassLoader loader;

        ContextClassLoaderInputStream(ByteArrayInputStream in, ClassLoader loader) throws IOException {
            super(in);
            this.loader = loader;
        }

        @Override
        protected Class<?> resolveClass(ObjectStreamClass desc) throws IOException, ClassNotFoundException {
            try {
                return Class.forName(desc.getName(), false, loader);
            } catch (ClassNotFoundException e) {
                // 基本类型与数组要走父类那套解析
                return super.resolveClass(desc);
            }
        }
    }
}
