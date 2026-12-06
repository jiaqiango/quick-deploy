package com.example.quickdeploy.config;

import com.example.quickdeploy.controller.DeployController;
import com.example.quickdeploy.repository.WorkspaceRepository;
import com.example.quickdeploy.service.BuildService;
import com.example.quickdeploy.service.DeployService;
import com.example.quickdeploy.service.ProjectService;
import com.example.quickdeploy.service.SourceUploadService;
import com.example.quickdeploy.spi.ConsolePlugin;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

public class DeployPlugin implements ConsolePlugin {
    @Override
    public Class<?> configuration() {
        return DeployConfiguration.class;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(DeployProperties.class)
    @Import({AsyncConfig.class, DeployController.class, WorkspaceRepository.class, BuildService.class,
            DeployService.class, ProjectService.class, SourceUploadService.class})
    static class DeployConfiguration {
    }
}
