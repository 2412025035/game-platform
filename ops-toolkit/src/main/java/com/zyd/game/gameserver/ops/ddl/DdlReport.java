package com.zyd.game.gameserver.ops.ddl;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * <b>一次批处理的报告</b>：计划、已成功、失败（含原始错误）、剩余未执行。
 *
 * <h2>为什么要落盘</h2>
 * 「哪些库已经跑过」是后续运维的判断依据，不能只留在控制台里（会话一关就没了）。
 * 报告里<b>不含口令</b>：实例只用 {@link DdlInstance#displayName()}。
 *
 * <h2>为什么失败后还要列出「剩余未执行」</h2>
 * 工具单库失败即停（见包注释）。如果报告只说「失败在 X 库」，运维不知道还有多少库没跑、
 * 是否可以从头重跑。列出剩余清单 + 「脚本幂等，可整批重跑」的提示，才能让人放心重跑。
 *
 * <p><b>不可变</b>：构造后只读。
 */
public final class DdlReport {

    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 一个「实例 + 库」目标。 */
    public record Target(String instance, String database) {

        public String display() {
            return instance + "/" + database;
        }
    }

    /** 失败目标与原始错误（{@code message} 已包含「第几条语句」等定位信息）。 */
    public record Failure(Target target, String error) {
    }

    private final DdlPlan plan;

    private final String scope;

    private final List<String> scriptNames;

    private final int statementCount;

    private final List<Target> succeeded;

    private final Failure failure;

    private final List<Target> remaining;

    private final LocalDateTime startedAt;

    private final Duration elapsed;

    public DdlReport(DdlPlan plan, String scope, List<String> scriptNames, int statementCount,
                     List<Target> succeeded, Failure failure, List<Target> remaining,
                     LocalDateTime startedAt, Duration elapsed) {
        this.plan = plan;
        this.scope = scope;
        this.scriptNames = List.copyOf(scriptNames);
        this.statementCount = statementCount;
        this.succeeded = List.copyOf(succeeded);
        this.failure = failure;
        this.remaining = List.copyOf(remaining);
        this.startedAt = startedAt;
        this.elapsed = elapsed;
    }

    /** 全部目标都成功。 */
    public boolean ok() {
        return failure == null && remaining.isEmpty();
    }

    public List<Target> succeeded() {
        return succeeded;
    }

    public Failure failure() {
        return failure;
    }

    public List<Target> remaining() {
        return remaining;
    }

    /** 一行摘要（控制台用）。 */
    public String summary() {
        return "结果：成功 " + succeeded.size() + " / 失败 " + (failure == null ? 0 : 1)
                + " / 剩余未执行 " + remaining.size()
                + "（计划 " + plan.databaseCount() + " 个库，脚本 " + scriptNames.size()
                + " 个 / " + statementCount + " 条语句）";
    }

    /** 完整报告正文（写文件与控制台共用同一份，避免两处格式漂移）。 */
    public List<String> lines() {
        List<String> lines = new ArrayList<String>();
        lines.add("DDL 批处理报告");
        lines.add("开始时间：" + TIME_FORMAT.format(startedAt));
        lines.add("耗时：" + elapsed.toMillis() + " ms");
        lines.add("作用范围：" + scope);
        lines.add("脚本：" + String.join(", ", scriptNames) + "（共 " + statementCount + " 条语句）");
        lines.add("计划：" + plan.instanceCount() + " 个实例 / " + plan.databaseCount() + " 个库");
        lines.add(summary());
        lines.add("");
        lines.addAll(plan.describe());
        lines.add("");
        lines.add("已成功（" + succeeded.size() + "）：");
        if (succeeded.isEmpty()) {
            lines.add("  （无）");
        }
        for (Target target : succeeded) {
            lines.add("  OK " + target.display());
        }
        if (failure != null) {
            lines.add("");
            lines.add("失败（1）：");
            lines.add("  FAIL " + failure.target().display());
            lines.add("  错误：" + failure.error());
            lines.add("");
            lines.add("剩余未执行（" + remaining.size() + "）：");
            if (remaining.isEmpty()) {
                lines.add("  （无）");
            }
            for (Target target : remaining) {
                lines.add("  待执行 " + target.display());
            }
            lines.add("");
            lines.add("提示：脚本必须幂等；修好失败原因后整批重跑即可（已成功的库再跑一遍是空操作）。");
        }
        return Collections.unmodifiableList(lines);
    }

    /**
     * 写报告文件（UTF-8、无 BOM、覆盖写）。
     *
     * @throws UncheckedIOException 写失败
     */
    public void writeTo(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            Path parent = normalized.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder text = new StringBuilder();
            for (String line : lines()) {
                text.append(line).append('\n');
            }
            Files.write(normalized, text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("<DdlReport> 写报告失败：" + normalized, e);
        }
    }
}
