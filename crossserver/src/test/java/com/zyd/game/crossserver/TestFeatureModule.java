package com.zyd.game.crossserver;

import java.util.LinkedHashMap;
import java.util.Map;

import com.zyd.game.rpc.crossserver.CrossServerHandler;

/**
 * 子进程里被 {@code ServiceLoader} 找到的<b>测试玩法</b>。
 *
 * <p><b>purpose 从哪来</b>：用例每轮生成一个唯一 purpose（避免与库里的历史数据撞），
 * 所以模块不能在源码里写死它 —— 由父进程通过 {@code -Dcrossserver.test.purpose=...} 显式转发
 * （子进程是独立 JVM，父进程的 {@code -D} 不会自动继承，见仓库约定）。
 *
 * <p><b>为什么装载时把组号直写 stdout</b>：子进程的日志走 slf4j（外层可能落文件），
 * 而用例要判读的是「这个进程装了几组」。这里用一行带固定前缀的<b>协议行</b>
 * （与 {@code READY} 同类，属于仓库允许直写流的三类例外）。
 */
public class TestFeatureModule implements CrossFeatureModule {

    /** 子进程每装载一个组就打一行；值就是组号。 */
    static final String LOADED_PREFIX = "[TestFeatureModule] LOADED group=";

    /** 对账钩子被调用时打一行（协议行）：用例据此确认「新主确实收到了旧主摘要」。 */
    static final String VERIFY_PREFIX = "[TestFeatureModule] VERIFY group=";

    static final String PURPOSE_PROPERTY = "crossserver.test.purpose";

    /** 每个 handle 睡多久（毫秒）：用来制造「交接时还有写在跑」。0 = 不睡。 */
    static final String SLOW_MS_PROPERTY = "crossserver.test.slowMs";

    /** 交接刷库时把「已处理条数」追加写进这个文件（用例据此判断有没有丢写）。 */
    static final String STATE_FILE_PROPERTY = "crossserver.test.stateFile";

    /**
     * 对账摘要模式：{@code honest}（真实摘要）/ {@code liar}（假摘要）/ {@code none}（不支持对账）。
     *
     * <p><b>为什么要有 liar</b>：真造出「新主拿到的状态与旧主刷库结果不一致」需要两份真实的库状态，
     * 那会让用例依赖业务写库。摘要模式只模拟<b>结论</b>：{@code liar} 时算出的摘要必然与旧主不同，
     * 对账必然不通过 —— 被测的是框架在「对账不通过」时的动作（不接客 + 请求回退），
     * 而不是业务怎么算摘要。
     *
     * <p><b>缺省是 {@code none}</b>：其余用例（交接一致性、切主时序）没有为对账准备摘要，
     * 缺省成 {@code honest} 会让它们的交接在对账这一步被拒 —— 那是本用例之外的行为改变。
     */
    static final String DIGEST_MODE_PROPERTY = "crossserver.test.digestMode";

    static final String DIGEST_MODE_HONEST = "honest";

    static final String DIGEST_MODE_LIAR = "liar";

    static final String DIGEST_MODE_NONE = "none";

    private static final java.util.concurrent.atomic.AtomicLong APPLIED =
            new java.util.concurrent.atomic.AtomicLong();

    /** 子类可换 purpose 的来源属性（活动 B 用另一个属性，见 {@link TestFeatureModuleB}）。 */
    protected String purposeProperty() {
        return PURPOSE_PROPERTY;
    }

    @Override
    public String purpose() {
        String purpose = System.getProperty(purposeProperty());
        if (purpose == null || purpose.isBlank()) {
            throw new IllegalStateException("缺少 -D" + purposeProperty()
                    + "：子进程必须由用例显式转发 purpose（父进程的 -D 不会继承）");
        }
        return purpose;
    }

    @Override
    public FeatureLifecycleType lifecycleType() {
        return FeatureLifecycleType.PERIODIC;
    }

    @Override
    public Map<String, CrossServerHandler> operations() {
        Map<String, CrossServerHandler> operations = new LinkedHashMap<>();
        // 回显负载：用例据此确认「请求真的落到了这个组」。
        operations.put("e2e.ping", call -> call.payload());
        // 慢操作：先睡再计数，用来验证「交接会等在跑的写」。
        operations.put("e2e.slow", call -> {
            long slowMs = slowMs();
            if (slowMs > 0) {
                try {
                    Thread.sleep(slowMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            APPLIED.incrementAndGet();
            return new byte[]{1};
        });
        operations.put("e2e.applied", call -> Long.toString(APPLIED.get())
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        return operations;
    }

    @Override
    public WarZoneUnit createUnit(WarZoneUnitContext context) {
        System.out.println(LOADED_PREFIX + context.groupIndex() + " purpose=" + context.purpose());
        return new WarZoneUnit() {
            @Override
            public void onLoad() {
            }

            @Override
            public void onDraining() {
            }

            @Override
            public void onFlushBeforeHandoff() {
                // 刷库 = 把「已处理条数」写出去（真实的玩法这里是自己的状态落库）。
                java.nio.file.Path state = stateFile();
                if (state == null) {
                    return;
                }
                try {
                    java.nio.file.Files.writeString(state,
                            "flushed=" + APPLIED.get() + "\n",
                            java.nio.charset.StandardCharsets.UTF_8,
                            java.nio.file.StandardOpenOption.CREATE,
                            java.nio.file.StandardOpenOption.APPEND);
                } catch (java.io.IOException e) {
                    throw new IllegalStateException("写交接状态失败：" + state, e);
                }
            }

            @Override
            public void onUnload() {
            }

            @Override
            public String stateDigest() {
                return switch (digestMode()) {
                    // 假摘要：与旧主的真实摘要必然不同 —— 模拟「新主拿到的状态与旧主刷库结果不一致」。
                    case DIGEST_MODE_LIAR -> "applied=" + (APPLIED.get() + 1_000L);
                    // 不支持对账：交接退化为「只靠顺序保证」，框架不会因此拒绝接手。
                    case DIGEST_MODE_NONE -> "";
                    default -> "applied=" + APPLIED.get();
                };
            }

            @Override
            public boolean onVerifyHandoff(String previousDigest) {
                String actual = stateDigest();
                boolean ok = actual.equals(previousDigest);
                System.out.println(VERIFY_PREFIX + context.groupIndex() + " expected=" + previousDigest
                        + " actual=" + actual + " ok=" + ok);
                return ok;
            }

            @Override
            public byte[] handle(String operation, byte[] payload) {
                return payload;
            }
        };
    }

    private static String digestMode() {
        String raw = System.getProperty(DIGEST_MODE_PROPERTY);
        return raw == null || raw.isBlank() ? DIGEST_MODE_NONE : raw.trim();
    }

    private static long slowMs() {
        String raw = System.getProperty(SLOW_MS_PROPERTY, "0");
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private static java.nio.file.Path stateFile() {
        String raw = System.getProperty(STATE_FILE_PROPERTY);
        return raw == null || raw.isBlank() ? null : java.nio.file.Path.of(raw);
    }
}