package com.example.quickdeploy.util;

import com.example.quickdeploy.common.BusinessException;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CommandUtils {

    private static final Pattern ARG_TOKEN_PATTERN = Pattern.compile("\"([^\"]*)\"|'([^']*)'|(\\S+)");
    private static final Pattern DANGEROUS_CHARS = Pattern.compile("[;&|`$><\\r\\n]");

    private CommandUtils() {
    }

    /**
     * 安全拆分命令行参数字符串为 Token 列表，并拒绝命令注入危险字符
     */
    public static List<String> parseSafeArgs(String rawArgs) {
        List<String> args = new ArrayList<>();
        if (!StringUtils.hasText(rawArgs)) {
            return args;
        }
        if (DANGEROUS_CHARS.matcher(rawArgs).find()) {
            throw new BusinessException(400, "Illegal characters detected in command arguments: " + rawArgs);
        }
        Matcher matcher = ARG_TOKEN_PATTERN.matcher(rawArgs);
        while (matcher.find()) {
            if (matcher.group(1) != null) {
                args.add(matcher.group(1));
            } else if (matcher.group(2) != null) {
                args.add(matcher.group(2));
            } else if (matcher.group(3) != null) {
                args.add(matcher.group(3));
            }
        }
        return args;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase().contains("win");
    }

    /**
     * 解析跨平台构建可执行文件（兼容 Windows 下的 .cmd / .bat 以及项目内置的 mvnw / gradlew）
     */
    public static String resolveBuildExecutable(Path workDir, String defaultBin, boolean isMaven) {
        boolean win = isWindows();
        // 优先检查项目根目录下是否自带 wrapper (mvnw / gradlew)
        if (isMaven) {
            Path wrapper = workDir.resolve(win ? "mvnw.cmd" : "mvnw");
            if (Files.isRegularFile(wrapper)) {
                if (!win) {
                    wrapper.toFile().setExecutable(true);
                }
                return wrapper.toAbsolutePath().toString();
            }
        } else {
            Path wrapper = workDir.resolve(win ? "gradlew.bat" : "gradlew");
            if (Files.isRegularFile(wrapper)) {
                if (!win) {
                    wrapper.toFile().setExecutable(true);
                }
                return wrapper.toAbsolutePath().toString();
            }
        }

        // 使用配置的默认命令，Windows 下自动补齐 .cmd / .bat
        if (win && !defaultBin.toLowerCase().endsWith(".cmd")
                && !defaultBin.toLowerCase().endsWith(".bat")
                && !defaultBin.toLowerCase().endsWith(".exe")) {
            return isMaven ? defaultBin + ".cmd" : defaultBin + ".bat";
        }
        return defaultBin;
    }

    /**
     * 解析 Java 可执行文件路径（支持按项目指定 jdkHome，否则使用当前环境变量或当前 JVM 的 java）
     */
    public static String resolveJavaExecutable(String jdkHome) {
        boolean win = isWindows();
        String binName = win ? "java.exe" : "java";

        if (StringUtils.hasText(jdkHome)) {
            Path customJava = Path.of(jdkHome, "bin", binName);
            if (!Files.exists(customJava)) {
                throw new BusinessException(400, "Java executable not found in configured jdkHome: " + customJava);
            }
            return customJava.toAbsolutePath().toString();
        }

        String currentJavaHome = System.getProperty("java.home");
        if (StringUtils.hasText(currentJavaHome)) {
            Path currentJava = Path.of(currentJavaHome, "bin", binName);
            if (Files.exists(currentJava)) {
                return currentJava.toAbsolutePath().toString();
            }
        }
        return "java";
    }
}
