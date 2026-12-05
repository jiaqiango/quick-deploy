package com.example.quickdeploy.plugin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PluginMainTest {
    @TempDir Path temporary;

    @Test
    void extractsAndStripsSingleAndTwoTokenOptions() {
        List<String> args = new ArrayList<>(List.of(
                "--server.port=9090",
                "--quick-deploy.remote-plugin-home=/tmp/first/",
                "--quick-deploy.remote-plugin-home", "/tmp/second/",
                "--other=1"
        ));
        assertEquals("/tmp/second/", PluginMain.extractOptionValue(args, "quick-deploy.remote-plugin-home"));
        PluginMain.stripOption(args, "quick-deploy.remote-plugin-home");
        assertEquals(List.of("--server.port=9090", "--other=1"), args);
        assertNull(PluginMain.extractOptionValue(args, "quick-deploy.remote-plugin-home"));
    }

    @Test
    void resolvePluginHomeHandlesEqualsTwoTokenAbsentAndTooLongPaths() throws Exception {
        Path cfgEquals = temporary.resolve("equals.json");
        Files.writeString(cfgEquals, "{\"appArgs\":\"--foo=bar --quick-deploy.remote-plugin-home=/tmp/qd-home/\"}");
        ProcessResult r1 = runResolve(cfgEquals);
        assertEquals(0, r1.exitCode, r1.output);
        assertEquals("/tmp/qd-home", r1.output.trim());

        Path cfgTwoToken = temporary.resolve("twotoken.json");
        Files.writeString(cfgTwoToken, "{\"appArgs\":\"--quick-deploy.remote-plugin-home /tmp/qd-home2/\"}");
        ProcessResult r2 = runResolve(cfgTwoToken);
        assertEquals(0, r2.exitCode, r2.output);
        assertEquals("/tmp/qd-home2", r2.output.trim());

        Path cfgEmpty = temporary.resolve("empty.json");
        Files.writeString(cfgEmpty, "{\"appArgs\":\"--server.port=9090\"}");
        ProcessResult r3 = runResolve(cfgEmpty);
        assertEquals(0, r3.exitCode, r3.output);
        assertEquals("", r3.output.trim());

        Path cfgTooLong = temporary.resolve("toolong.json");
        String longHome = "/" + "a".repeat(95);
        Files.writeString(cfgTooLong, "{\"appArgs\":\"--quick-deploy.remote-plugin-home=" + longHome + "\"}");
        ProcessResult r4 = runResolve(cfgTooLong);
        assertNotEquals(0, r4.exitCode);
        assertTrue(r4.output.contains("87"), r4.output);
    }

    private static ProcessResult runResolve(Path configFile) throws Exception {
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        Process p = new ProcessBuilder(javaBin, "-cp", System.getProperty("java.class.path"),
                PluginMain.class.getName(), "resolve-plugin-home", "--request", configFile.toString())
                .redirectErrorStream(true).start();
        String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new ProcessResult(p.waitFor(), output);
    }

    private record ProcessResult(int exitCode, String output) {}
}
