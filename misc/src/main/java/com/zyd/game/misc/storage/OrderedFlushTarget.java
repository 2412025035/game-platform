package com.zyd.game.misc.storage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.zyd.game.misc.writebehind.FlushTarget;

/**
 * <b>把一个模块的多个刷库步骤按顺序串起来</b>：前一步失败，后面的步骤这一轮就不做。
 *
 * <h2>为什么顺序要显式表达</h2>
 * 物品模块的落库顺序是<b>余额快照 → 命令记录 → 流水</b>。反过来（命令记录先落库）的
 * 崩溃窗口是「重试被判重挡下、而余额还没写」—— 那是静默少发，不可自愈。
 * 顺序如果只靠「注册表按注册顺序遍历」来表达，下一个人调整注册顺序就会破掉它，
 * 而且没有任何测试会红。所以顺序写在这里，并配用例。
 *
 * <h2>兜底（关服落盘）怎么带步骤号</h2>
 * {@link #snapshotPending()} 给每个条目加一个 {@code step} 字段，
 * {@link #restorePending(List)} 按它分回各步骤 —— 补写时仍然按顺序刷。
 *
 * <p><b>并发</b>：与 {@link FlushTarget} 一致（调度线程 + 关服线程）。
 */
public final class OrderedFlushTarget implements FlushTarget {

    private final String name;

    private final List<FlushStep> steps;

    private final long defaultIntervalMs;

    private final long minIntervalMs;

    private final long maxIntervalMs;

    /**
     * @param name              模块名（{@code FlushTarget.name()}，也是参数表里的表名）
     * @param steps             按落库顺序排列的步骤（不能为空）
     * @param defaultIntervalMs 默认刷库间隔
     * @param minIntervalMs     最小间隔
     * @param maxIntervalMs     最大间隔（= 崩溃最多丢多久）
     */
    public OrderedFlushTarget(String name, List<FlushStep> steps, long defaultIntervalMs,
                              long minIntervalMs, long maxIntervalMs) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("模块名不能为空");
        }
        if (steps == null || steps.isEmpty()) {
            throw new IllegalArgumentException("步骤不能为空：没有步骤的刷库目标没有意义");
        }
        this.name = name;
        this.steps = List.copyOf(steps);
        this.defaultIntervalMs = defaultIntervalMs;
        this.minIntervalMs = minIntervalMs;
        this.maxIntervalMs = maxIntervalMs;
    }

    @Override
    public String name() {
        return name;
    }

    @Override
    public long defaultIntervalMs() {
        return defaultIntervalMs;
    }

    @Override
    public long minIntervalMs() {
        return minIntervalMs;
    }

    @Override
    public long maxIntervalMs() {
        return maxIntervalMs;
    }

    @Override
    public int pendingCount() {
        int total = 0;
        for (FlushStep step : steps) {
            total += step.pendingCount();
        }
        return total;
    }

    /**
     * 按顺序刷。
     *
     * @throws StepFailedException 某一步失败（前面的步骤已经成功；后面的步骤本轮不做）
     */
    @Override
    public FlushOutcome flush() {
        int written = 0;
        StringBuilder detail = new StringBuilder();
        for (int index = 0; index < steps.size(); index++) {
            FlushStep step = steps.get(index);
            if (step.pendingCount() == 0) {
                continue;
            }
            FlushOutcome outcome;
            try {
                outcome = step.flush();
            } catch (RuntimeException e) {
                throw new StepFailedException(name, index, steps.size(), e);
            }
            written += outcome.written();
            if (outcome.written() > 0) {
                if (detail.length() > 0) {
                    detail.append(' ');
                }
                detail.append("step").append(index).append('=').append(outcome.written());
            }
        }
        return new FlushOutcome(written, detail.toString());
    }

    @Override
    public List<Map<String, Object>> snapshotPending() {
        List<Map<String, Object>> all = new ArrayList<>();
        for (int index = 0; index < steps.size(); index++) {
            for (Map<String, Object> entry : steps.get(index).snapshotPending()) {
                Map<String, Object> wrapper = new LinkedHashMap<>(entry);
                wrapper.put("step", index);
                all.add(wrapper);
            }
        }
        return all;
    }

    @Override
    public int restorePending(List<Map<String, Object>> entries) {
        if (entries == null || entries.isEmpty()) {
            return 0;
        }
        Map<Integer, List<Map<String, Object>>> byStep = new LinkedHashMap<>();
        for (Map<String, Object> entry : entries) {
            if (!(entry.get("step") instanceof Number number)) {
                throw new IllegalArgumentException("兜底条目缺少 step 字段，无法判断属于哪个步骤：" + entry);
            }
            Map<String, Object> payload = new LinkedHashMap<>(entry);
            payload.remove("step");
            byStep.computeIfAbsent(number.intValue(), ignored -> new ArrayList<>()).add(payload);
        }
        int restored = 0;
        for (Map.Entry<Integer, List<Map<String, Object>>> entry : byStep.entrySet()) {
            int index = entry.getKey();
            if (index < 0 || index >= steps.size()) {
                throw new IllegalArgumentException("兜底条目里的步骤号 " + index
                        + " 超出范围（本模块有 " + steps.size() + " 个步骤）："
                        + "可能是模块改了步骤顺序或删了步骤，需要人判断怎么补写");
            }
            restored += steps.get(index).restorePending(entry.getValue());
        }
        return restored;
    }

    /** 某一步刷库失败（带步骤号与模块名，便于定位是哪张表）。 */
    public static final class StepFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String module;

        private final int stepIndex;

        private final int stepCount;

        StepFailedException(String module, int stepIndex, int stepCount, RuntimeException cause) {
            super("模块「" + module + "」的第 " + stepIndex + " 步（共 " + stepCount
                    + " 步）刷库失败，后续步骤本轮不做（顺序不能乱）：" + cause.getMessage(), cause);
            this.module = module;
            this.stepIndex = stepIndex;
            this.stepCount = stepCount;
        }

        public String module() {
            return module;
        }

        public int stepIndex() {
            return stepIndex;
        }

        public int stepCount() {
            return stepCount;
        }
    }
}
