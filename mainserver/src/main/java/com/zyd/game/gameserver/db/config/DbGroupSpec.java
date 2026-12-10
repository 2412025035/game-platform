package com.zyd.game.gameserver.db.config;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 一个库组（{@code LogicDbSource.GroupName} 的一组库）：<b>实现类 + 组名 + 组级属性 + 成员库</b>。
 *
 * <p><b>定位</b>：{@link ResourceDbConfigLoader} 的产物。{@link #className()} 是资源库
 * {@code dbGroup/dbGroupClassName} 的值（基线里是 {@code SingleDbGroup} /
 * {@code IdSingleDbGroup} / {@code IdSegmentHashDbGroup}），决定「按什么规则从组里挑库」。
 * 选库算法的实现在 S3。
 *
 * <p><b>并发</b>：不可变；可安全共享。
 */
public final class DbGroupSpec {

    private final String className;
    private final String groupName;
    private final Map<String, String> otherProperties;
    private final List<DbSpec> dbs;

    public DbGroupSpec(String className, String groupName, Map<String, String> otherProperties, List<DbSpec> dbs) {
        this.className = className;
        this.groupName = groupName;
        this.otherProperties = otherProperties == null ? Collections.<String, String>emptyMap()
                : Collections.unmodifiableMap(otherProperties);
        this.dbs = dbs == null ? Collections.<DbSpec>emptyList() : Collections.unmodifiableList(dbs);
    }

    /** 库组实现类名（{@code dbGroup/dbGroupClassName}）。 */
    public String className() {
        return className;
    }

    public String groupName() {
        return groupName;
    }

    /** 组级属性（{@code dbGroup} 作用域下的全部键，如 {@code availableIdRanges} / {@code segmentedStep}）。 */
    public Map<String, String> otherProperties() {
        return otherProperties;
    }

    public List<DbSpec> dbs() {
        return dbs;
    }

    @Override
    public String toString() {
        return "DbGroupSpec[groupName=" + groupName + ", className=" + className + ", dbs=" + dbs.size() + ']';
    }
}
