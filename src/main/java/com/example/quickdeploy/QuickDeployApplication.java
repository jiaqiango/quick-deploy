package com.example.quickdeploy;

import com.example.quickdeploy.config.DeployProperties;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableAsync
@EnableScheduling
@EnableConfigurationProperties(DeployProperties.class)
public class QuickDeployApplication {

    public static void main(String[] args) {
        SpringApplication.run(QuickDeployApplication.class, args);
    }
}
