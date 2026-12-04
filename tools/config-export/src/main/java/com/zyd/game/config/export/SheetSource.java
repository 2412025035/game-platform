package com.zyd.game.config.export;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * <b>工作簿的读取端口</b>：把「怎么从 xlsx 里取单元格」与「怎么校验」分开。
 *
 * <p><b>为什么要有这个端口</b>：校验规则不该依赖 POI。有了它，用例可以喂构造好的
 * {@link SheetGrid}（不需要造 xlsx），而真正读文件的实现只有 {@link XlsxSheetSource} 一个类。
 * 这与 {@code misc} 里 {@code ConfigRowSource} 的取舍相同：把「连库」与「解析」分开。
 *
 * <p><b>契约</b>：
 * <ul>
 *   <li>返回每个 Sheet 的原始网格，顺序与工作簿里的 Sheet 顺序一致；</li>
 *   <li>{@code null} 表示空格子，空串表示「单元格里是一个空字符串」——两者不能合并；</li>
 *   <li>读取阶段发现的问题（合并单元格、公式、错误单元格）放在 {@code problems} 里，
 *       <b>不要</b>因为一处问题就抛异常：一次要报全。</li>
 * </ul>
 *
 * <p><b>并发</b>：实现必须可被多个线程同时调用（将来并行校验多个工作簿）。
 */
public interface SheetSource {

    /**
     * 读一个工作簿。
     *
     * @param workbook xlsx 文件
     * @return 每个 Sheet 的网格（含读取期问题）
     * @throws IOException 文件读不了（不存在 / 不是 xlsx / 被占用）
     */
    List<SheetGrid> read(Path workbook) throws IOException;
}
