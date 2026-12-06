package fixture;

import com.example.quickdeploy.spi.ConsolePlugin;
import com.example.quickdeploy.spi.PluginWork;
import jakarta.annotation.PreDestroy;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.Environment;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

public class FixturePlugin implements ConsolePlugin {
    @Override
    public Class<?> configuration() {
        return Config.class;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @Import(Api.class)
    public static class Config {
        @Bean(destroyMethod = "shutdown")
        ExecutorService workExecutor() {
            return Executors.newSingleThreadExecutor();
        }
    }

    @RestController
    @RequestMapping("FIXTURE_PREFIX")
    public static class Api {
        private final PluginWork work;
        private final ExecutorService executor;
        private final Path directory;
        private final String version;
        private final AtomicInteger sequence = new AtomicInteger();

        public Api(PluginWork work, ExecutorService executor, Environment env) throws Exception {
            this.work = work;
            this.executor = executor;
            directory = Path.of(env.getRequiredProperty("fixture.directory"));
            version = Path.of(FixturePlugin.class.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .getParent().getFileName().toString();
            if (version.equals("bad")) throw new IllegalStateException("Fixture cannot start");
        }

        @GetMapping
        public String version() {
            return version;
        }

        @PostMapping("/upload")
        public String upload(@RequestPart("file") MultipartFile file) {
            return version + ":" + file.getSize();
        }

        @PostMapping("/tasks")
        public int submit() {
            int task = sequence.incrementAndGet();
            work.execute(executor, () -> waitForSignal("task-" + task));
            return task;
        }

        @GetMapping("/slow")
        public String slow() {
            waitForSignal("http");
            return version;
        }

        @Scheduled(fixedDelay = 50)
        public void scheduled() {
            if ("FIXTURE_PREFIX".equals("/api/git-mirrors") && Files.exists(directory.resolve("start-scheduled"))) {
                work.runScheduled(() -> {
                    if (Files.notExists(directory.resolve(version + "-scheduled"))) {
                        waitForSignal("scheduled");
                    }
                });
            }
        }

        private void waitForSignal(String name) {
            try {
                Files.createFile(directory.resolve(version + "-" + name));
                long deadline = System.nanoTime() + 15_000_000_000L;
                while (!Files.exists(directory.resolve("release-" + name))) {
                    if (System.nanoTime() >= deadline) throw new IllegalStateException("Missing fixture signal: " + name);
                    Thread.sleep(15);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.io.IOException e) {
                throw new IllegalStateException(e);
            }
        }

        @PreDestroy
        void close() throws java.io.IOException {
            Files.writeString(directory.resolve(version + ".closed"), version);
        }
    }
}
