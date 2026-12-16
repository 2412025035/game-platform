package com.zyd.game.base.util;

import java.io.File;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.MonthDay;
import java.time.OffsetDateTime;
import java.time.OffsetTime;
import java.time.Period;
import java.time.Year;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Currency;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * <b>字符串到 Java 类型的转换</b>：配置表、命令行、属性文件里的值都是字符串，
 * 这里给出唯一一套「怎么转」的口径。
 *
 * <p><b>为什么不用第三方的属性注入</b>：只需要「按 setter 名写配置」这一件事，
 * 却会把 JCL（commons-logging）带进运行期闭包，与 SLF4J 桥形成 split package
 * （见 {@code THIRD-PARTY-LICENSES.md} §5.3）。这里的覆盖面按 JDK 类型逐个列出，
 * 不靠「碰巧能转」。
 *
 * <h2>支持的转换</h2>
 * <ul>
 *   <li>{@code String} / {@code CharSequence} / {@code Object}：原样返回（不 trim）；</li>
 *   <li>八种原始类型与包装类：{@code boolean}（true/false、yes/no、on/off、1/0）、
 *       {@code char}（恰好一个字符）、整型、浮点；</li>
 *   <li>{@code BigDecimal} / {@code BigInteger}；</li>
 *   <li>{@code enum}：先按 {@code valueOf}，再按忽略大小写唯一匹配；</li>
 *   <li>{@code Class<?>}：{@code Class.forName}（只用于可信配置，不要转用户输入）；</li>
 *   <li>数组：按逗号拆分后逐个转换元素；</li>
 *   <li>常见 JDK 值类型：{@code UUID} / {@code Locale} / {@code Currency} / {@code TimeZone} /
 *       {@code Pattern} / {@code Charset} / {@code File} / {@code Path} / {@code URI} / {@code URL}；
 *       {@code Duration}（ISO-8601，如 {@code PT30S}）与其它 {@code java.time} 类型的标准解析；
 *       {@code java.util.Date} 与 {@code java.sql.Timestamp} 按 epoch 毫秒，
 *       {@code java.sql.Date} / {@code java.sql.Time} 按 {@code yyyy-MM-dd} / {@code HH:mm:ss}；</li>
 *   <li>其它类型：抛 {@link IllegalArgumentException} 并写明目标类型，而不是猜。</li>
 * </ul>
 *
 * <p><b>并发</b>：纯静态函数，无状态。
 */
public final class Converts {

    private Converts() {
    }

    /**
     * 把字符串转成 {@code type}。
     *
     * @param text 原始文本；{@code null} 时：包装类型返回 {@code null}，原始类型抛异常
     * @param type 目标类型，不能为 {@code null}
     * @return 转换后的值
     * @throws IllegalArgumentException 无法转换（信息里带目标类型，值本身不回显，避免泄露口令）
     */
    public static Object to(String text, Class<?> type) {
        Objects.requireNonNull(type, "type");
        if (text == null) {
            if (type.isPrimitive()) {
                throw new IllegalArgumentException("原始类型不接受 null：" + type.getName());
            }
            return null;
        }
        if (type == String.class || type == CharSequence.class || type == Object.class) {
            return text;
        }
        String v = text.trim();

        if (type == boolean.class || type == Boolean.class) {
            return toBoolean(v, text);
        }
        if (type == char.class || type == Character.class) {
            if (text.length() != 1) {
                throw new IllegalArgumentException("char 需要恰好一个字符，实际长度=" + text.length());
            }
            return text.charAt(0);
        }
        if (type == byte.class || type == Byte.class) {
            return Byte.valueOf(v);
        }
        if (type == short.class || type == Short.class) {
            return Short.valueOf(v);
        }
        if (type == int.class || type == Integer.class) {
            return Integer.valueOf(v);
        }
        if (type == long.class || type == Long.class) {
            return Long.valueOf(v);
        }
        if (type == float.class || type == Float.class) {
            return Float.valueOf(v);
        }
        if (type == double.class || type == Double.class) {
            return Double.valueOf(v);
        }
        if (type == BigDecimal.class) {
            return new BigDecimal(v);
        }
        if (type == BigInteger.class) {
            return new BigInteger(v);
        }
        if (type.isEnum()) {
            return toEnum(v, type);
        }
        if (type == Class.class) {
            try {
                return Class.forName(v);
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("类不存在：" + v, e);
            }
        }
        if (type.isArray()) {
            return toArray(text, type.getComponentType());
        }
        if (type == UUID.class) {
            return UUID.fromString(v);
        }
        if (type == Locale.class) {
            return Locale.forLanguageTag(v.replace('_', '-'));
        }
        if (type == Currency.class) {
            return Currency.getInstance(v.toUpperCase(Locale.ROOT));
        }
        if (type == TimeZone.class) {
            return TimeZone.getTimeZone(v);
        }
        if (type == Pattern.class) {
            return Pattern.compile(text);
        }
        if (type == Charset.class) {
            return Charset.forName(v);
        }
        if (type == File.class) {
            return new File(text);
        }
        if (type == Path.class) {
            return Paths.get(text);
        }
        if (type == URI.class) {
            return URI.create(v);
        }
        if (type == URL.class) {
            try {
                return URI.create(v).toURL();
            } catch (java.net.MalformedURLException | IllegalArgumentException e) {
                throw new IllegalArgumentException("不是合法的 URL：" + v, e);
            }
        }
        if (type == Duration.class) {
            return Duration.parse(v);
        }
        if (type == Period.class) {
            return Period.parse(v);
        }
        if (type == Instant.class) {
            return Instant.parse(v);
        }
        if (type == LocalDate.class) {
            return LocalDate.parse(v);
        }
        if (type == LocalTime.class) {
            return LocalTime.parse(v);
        }
        if (type == LocalDateTime.class) {
            return LocalDateTime.parse(v);
        }
        if (type == OffsetTime.class) {
            return OffsetTime.parse(v);
        }
        if (type == OffsetDateTime.class) {
            return OffsetDateTime.parse(v);
        }
        if (type == ZonedDateTime.class) {
            return ZonedDateTime.parse(v);
        }
        if (type == ZoneId.class) {
            return ZoneId.of(v);
        }
        if (type == ZoneOffset.class) {
            return ZoneOffset.of(v);
        }
        if (type == Year.class) {
            return Year.parse(v);
        }
        if (type == YearMonth.class) {
            return YearMonth.parse(v);
        }
        if (type == MonthDay.class) {
            return MonthDay.parse(v);
        }
        if (type == java.util.Date.class) {
            return new java.util.Date(Long.parseLong(v));
        }
        if (type == java.sql.Timestamp.class) {
            return new java.sql.Timestamp(Long.parseLong(v));
        }
        if (type == java.sql.Date.class) {
            return java.sql.Date.valueOf(v);
        }
        if (type == java.sql.Time.class) {
            return java.sql.Time.valueOf(v);
        }
        throw new IllegalArgumentException("不支持从字符串转换的目标类型：" + type.getName());
    }

    private static Boolean toBoolean(String v, String original) {
        switch (v.toLowerCase(Locale.ROOT)) {
            case "true":
            case "yes":
            case "on":
            case "1":
                return Boolean.TRUE;
            case "false":
            case "no":
            case "off":
            case "0":
                return Boolean.FALSE;
            default:
                throw new IllegalArgumentException(
                        "布尔值只接受 true/false（或 yes/no、on/off、1/0），实际=" + original);
        }
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Object toEnum(String v, Class<?> type) {
        Class<? extends Enum> enumType = (Class<? extends Enum>) type;
        try {
            return Enum.valueOf(enumType, v);
        } catch (IllegalArgumentException ignored) {
            Object match = null;
            for (Object constant : enumType.getEnumConstants()) {
                if (((Enum) constant).name().equalsIgnoreCase(v)) {
                    if (match != null) {
                        throw new IllegalArgumentException("枚举值不唯一（忽略大小写）：" + type.getName() + "=" + v);
                    }
                    match = constant;
                }
            }
            if (match == null) {
                throw new IllegalArgumentException("枚举值不存在：" + type.getName() + "=" + v);
            }
            return match;
        }
    }

    private static Object toArray(String text, Class<?> component) {
        if (text.isEmpty()) {
            return java.lang.reflect.Array.newInstance(component, 0);
        }
        String[] parts = text.split(",", -1);
        Object array = java.lang.reflect.Array.newInstance(component, parts.length);
        for (int i = 0; i < parts.length; i++) {
            java.lang.reflect.Array.set(array, i, to(parts[i], component));
        }
        return array;
    }
}
