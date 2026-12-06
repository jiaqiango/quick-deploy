package com.example.quickdeploy.config;

import com.example.quickdeploy.controller.GitMirrorController;
import com.example.quickdeploy.repository.GitMirrorRepository;
import com.example.quickdeploy.service.GitEmailRewriteEngine;
import com.example.quickdeploy.service.GitInboxScheduler;
import com.example.quickdeploy.service.GitMirrorService;
import com.example.quickdeploy.service.JGitRepositoryClient;
import com.example.quickdeploy.spi.ConsolePlugin;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

public class GitMirrorPlugin implements ConsolePlugin {
    @Override
    public Class<?> configuration() {
        return GitMirrorConfiguration.class;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableScheduling
    @EnableConfigurationProperties(GitProperties.class)
    @Import({GitMirrorController.class, GitMirrorRepository.class, GitEmailRewriteEngine.class,
            GitInboxScheduler.class, GitMirrorService.class, JGitRepositoryClient.class})
    static class GitMirrorConfiguration {
        @Bean
        ThreadPoolTaskScheduler taskScheduler() {
            var scheduler = new ThreadPoolTaskScheduler();
            scheduler.setThreadNamePrefix("git-inbox-");
            scheduler.setRemoveOnCancelPolicy(true);
            return scheduler;
        }
    }
}
