package com.zyd.game.config.export;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * <b>跑 Luban 并收集输出</b>：把「启动子进程、读输出、等退出码」这一小段单独拿出来。
 *
 * <h2>为什么单独一个类</h2>
 * 导出（{@link LubanExportMain}）与页面校验（{@link LubanStudioService}）都要跑同一个命令，
 * 只是对输出的处理不同：前者打印，后者要变成可读的报告。各写一遍 ProcessBuilder
 * 会让「超时、编码、环境变量」这几处细节漂移。
 *
 * <h2>环境</h2>
 * Luban 是 .NET apphost，需要 {@code DOTNET_ROOT} 下找得到共享运行时。
 * 父进程的 {@code -D} 不会被子进程继承，所以这里显式补 {@code DOTNET_ROOT}
 * （用户级安装在 {@code %USERPROFILE%\.dotnet} 时）。
 *
 * <p><b>并发</b>：无静态可变状态，可并发调用（每次一个新进程）。
 */
final class LubanProcess {

    private LubanProcess() {
    }

    /** 子进程结果。 */
    record Result(int exitCode, String output) {
    }

    /**
     * 执行命令并收集合并后的输出（stdout + stderr）。
     *
     * @param executable 可执行文件（用于取父目录作为工作目录）
     * @param command    完整命令行
     * @param workDir    工作目录（{@code null} = 继承）
     */
    static Result exec(Path executable, List<String> command, Path workDir) {
        ProcessBuilder pb = new ProcessBuilder(command);
        if (workDir != null) {
            pb.directory(workDir.toFile());
        }
        pb.redirectErrorStream(true);
        applyDotnetRoot(pb);
        StringBuilder output = new StringBuilder();
        try {
            Process process = pb.start();
            try (var reader = process.inputReader(StandardCharsets.UTF_8)) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            return new Result(process.waitFor(), output.toString());
        } catch (IOException e) {
            throw new IllegalStateException("启动 Luban 失败：" + executable, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Luban 被中断", e);
        }
    }

    private static void applyDotnetRoot(ProcessBuilder pb) {
        String dotnetRoot = System.getenv("DOTNET_ROOT");
        if (dotnetRoot != null && !dotnetRoot.isBlank()) {
            return;
        }
        String userProfile = System.getenv("USERPROFILE");
        if (userProfile == null || userProfile.isBlank()) {
            return;
        }
        Path guess = Path.of(userProfile, ".dotnet");
        if (java.nio.file.Files.isDirectory(guess)) {
            pb.environment().put("DOTNET_ROOT", guess.toString());
        }
    }

    /** 供报告使用的输出截断（Luban 失败时会打几十行，全塞进一条问题里没人读）。 */
    static String truncate(String text, int maxChars) {
        if (text == null) {
            return "";
        }
        String trimmed = text.strip();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars) + "\n…（已截断）";
    }

    /** 取输出里第一批看起来像错误的行（给报告用）。 */
    static List<String> errorLines(String output) {
        List<String> lines = new ArrayList<>();
        if (output == null) {
            return lines;
        }
        for (String line : output.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.contains("|ERROR|") || trimmed.startsWith("错误") || trimmed.contains("运行失败")) {
                lines.add(trimmed);
            }
        }
        return lines;
    }
}
