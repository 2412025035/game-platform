package com.zyd.game.config.schema;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * <b>一个字段的声明</b>：来自表描述符（XML）里的 {@code <Field>}。
 *
 * <h2>为什么用中文列名定位，而不是列号</h2>
 * 列号会随着「在前面插一列」而整体错位，而错位后<b>输出看起来完全正常</b>——
 * 值都在，只是每一列的含义都错了一位。中文列名是人在表里能看见的东西，
 * 插列不会改变它。旧导表工具的 {@code ${物品上限}} 就是这个思路，本类沿用。
 *
 * <h2>为什么字段声明在描述符里，而不是 Excel 表头</h2>
 * 两条路都能做到「只有一份 schema」，取舍见 docs/config-strategy.md §4.4：
 * <ul>
 *   <li>放表头：策划能自己加字段，但要求策划会写 {@code int:>=0}，而且 Excel 是二进制、评审看不见；</li>
 *   <li>放描述符（本方案）：程序负责类型，XML 可 diff、可评审、可写注释；策划只填数据。</li>
 * </ul>
 * 代码不读的列，策划填了也没有意义 —— 所以「加字段要动描述符」不是负担，而是正确的边界。
 *
 * <p><b>并发</b>：不可变，可跨线程传递。
 *
 * @param name         字段名（产物里的 JSON 键，也是 Java 属性名）
 * @param column       Excel 第 1 行的中文列名（用来在表里定位这一列）
 * @param kind         类型
 * @param key          是否主键成员
 * @param required     是否不允许为空（{@code optional="true"} 的字段为 {@code false}）
 * @param min          整数下界（含）；{@code null} 表示不限
 * @param max          整数上界（含）；{@code null} 表示不限
 * @param maxLength    字符串最大长度；{@code null} 表示不限
 * @param enumValues   枚举取值（保序）；非枚举类型为空集
 * @param refTarget    外键目标表名；非外键类型为 {@code null}
 * @param refRequireAll 是否要求父表每个主键在子表至少出现一次（类型文本末尾的 {@code !}）
 * @param defaultValue 空单元格时取的值；{@code null} 表示没有默认值（空就是空）
 */
public record FieldSpec(
        String name,
        String column,
        FieldKind kind,
        boolean key,
        boolean required,
        Long min,
        Long max,
        Integer maxLength,
        Set<String> enumValues,
        String refTarget,
        boolean refRequireAll,
        String defaultValue) {

    public FieldSpec {
        // 用 LinkedHashSet 而不是 Set.copyOf：枚举取值的顺序要能原样写回描述符与报错信息，
        // 而 Set.copyOf 的迭代顺序未定义 —— 那会让同一份配置两次生成不同的文本。
        enumValues = enumValues == null
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(enumValues));
    }

    /**
     * 字段类型。
     *
     * <p><b>为什么没有 FLOAT 而叫 DECIMAL</b>：配置里的浮点数几乎都是比例（万分比、百分比），
     * 用 {@code double} 比较会得到 {@code 0.1+0.2 != 0.3} 这类结果。本层只做「能不能解析成小数」
     * 的校验；运行期用整数（万分比）还是 {@code BigDecimal} 由消费方决定，不在这里假设。
     */
    public enum FieldKind {
        /** 整数。 */
        INT,
        /** 小数。 */
        DECIMAL,
        /** 布尔，只认 {@code true} / {@code false}（不认 1 / 0 / yes）。 */
        BOOL,
        /** 字符串。 */
        STRING,
        /** 枚举，取值必须在声明集合内。 */
        ENUM,
        /** 日期，只认 {@code yyyy-MM-dd}。 */
        DATE,
        /** 外键，值必须是目标表的主键之一。 */
        REF
    }

    /** 给人看的名字：就是 Excel 里的中文列名。 */
    public String displayName() {
        return column == null || column.isEmpty() ? name : column;
    }

    public boolean isRef() {
        return kind == FieldKind.REF;
    }

    /** 空单元格是否有默认值可填。 */
    public boolean hasDefault() {
        return defaultValue != null;
    }

    /** 类型文本（与描述符里 {@code type="..."} 同一种文法），用于报错。 */
    public String typeText() {
        return TypeText.format(this);
    }

    /** 报错时用的「期望」串，例如 {@code int 1..9999}、{@code enum(clamp,mail)}。 */
    public String expectation() {
        StringBuilder text = new StringBuilder(kind.name().toLowerCase(java.util.Locale.ROOT));
        switch (kind) {
            case INT:
                if (min != null && max != null) {
                    text.append(' ').append(min).append("..").append(max);
                } else if (min != null) {
                    text.append(" >=").append(min);
                } else if (max != null) {
                    text.append(" 最多 ").append(max);
                }
                break;
            case STRING:
                if (maxLength != null) {
                    text.append(" 长度最多 ").append(maxLength);
                }
                break;
            case ENUM:
                text.append('(').append(String.join(",", enumValues)).append(')');
                break;
            case REF:
                text.append('(').append(refTarget).append(')');
                if (refRequireAll) {
                    text.append(" 且父表每个主键都必须出现");
                }
                break;
            default:
                break;
        }
        if (required) {
            text.append("，必填");
        } else if (defaultValue != null) {
            text.append("，可空（默认 ").append(defaultValue).append('）');
        }
        return text.toString();
    }
}
