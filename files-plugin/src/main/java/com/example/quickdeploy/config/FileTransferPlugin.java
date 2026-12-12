package com.example.quickdeploy.config;

import com.example.quickdeploy.controller.FileTransferController;
import com.example.quickdeploy.service.FileTransferService;
import com.example.quickdeploy.spi.ConsolePlugin;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

/**
 * ConsolePlugin entry point for the file transfer plugin.
 */
public class FileTransferPlugin implements ConsolePlugin {
    @Override
    public Class<?> configuration() {
        return FileTransferConfiguration.class;
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(FileTransferProperties.class)
    @Import({FileTransferController.class, FileTransferService.class})
    static class FileTransferConfiguration {
    }
}
