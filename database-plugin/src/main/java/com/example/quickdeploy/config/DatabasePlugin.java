package com.example.quickdeploy.config;

import com.example.quickdeploy.controller.DatabaseController;
import com.example.quickdeploy.repository.DatabaseConnectionRepository;
import com.example.quickdeploy.service.DatabaseClient;
import com.example.quickdeploy.service.DatabaseService;
import com.example.quickdeploy.spi.ConsolePlugin;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

public class DatabasePlugin implements ConsolePlugin {
    @Override
    public Class<?> configuration() {
        return DatabaseConfiguration.class;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(WorkspaceProperties.class)
    @Import({DatabaseController.class, DatabaseConnectionRepository.class, DatabaseClient.class, DatabaseService.class})
    static class DatabaseConfiguration {
    }
}
