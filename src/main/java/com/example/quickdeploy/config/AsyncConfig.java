package com.example.quickdeploy.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.Executor;

@Configuration
public class AsyncConfig {

    @Bean(name = "buildTaskExecutor")
    public Executor buildTaskExecutor(ConsoleHandover handover) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor() {
            @Override
            public void execute(Runnable task) {
                handover.beginBackgroundTask();
                try {
                    super.execute(() -> {
                        try {
                            task.run();
                        } finally {
                            handover.finishBackgroundTask();
                        }
                    });
                } catch (RuntimeException | Error ex) {
                    handover.finishBackgroundTask();
                    throw ex;
                }
            }
        };
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(8);
        executor.setQueueCapacity(32);
        executor.setThreadNamePrefix("build-worker-");
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(60);
        executor.initialize();
        return executor;
    }
}
