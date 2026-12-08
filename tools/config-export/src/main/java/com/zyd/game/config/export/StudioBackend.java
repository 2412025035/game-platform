package com.zyd.game.config.export;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * <b>config-studio 的业务后端</b>：页面只认这张脸。
 *
 * <h2>为什么保留这一层（只剩一个实现）</h2>
 * 当前唯一实现是 {@link LubanStudioService}。留着接口不是为了「以后可能换」，
 * 而是为了让 HTTP 层与用例可以注入假实现 —— 页面路由、请求体解析、状态码这些行为
 * 不需要真的跑一次 Luban 才能测。
 *
 * <p><b>并发</b>：实现由 HTTP 线程池并发调用；实现必须无状态或内部串行化导出。
 */
public interface StudioBackend {

    /** 列出可导出的单元。 */
    List<StudioReport.WorkbookItem> scan(Path root) throws IOException;

    /** 校验（不写产物）。 */
    StudioReport.CheckReport check(List<Path> units) throws IOException;

    /** 校验并导出到 {@code outDir}。 */
    StudioReport.ExportReport export(List<Path> units, Path outDir) throws IOException;
}
