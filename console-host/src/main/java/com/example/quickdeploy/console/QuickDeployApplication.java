package com.example.quickdeploy.console;

import com.example.quickdeploy.common.GlobalExceptionHandler;
import com.example.quickdeploy.config.ApiTokenFilter;
import com.example.quickdeploy.config.ConsoleHandover;
import com.example.quickdeploy.config.ConsoleHandoverFilter;
import com.example.quickdeploy.config.ConsoleProperties;
import com.example.quickdeploy.controller.ConsoleHandoverController;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Import;

@SpringBootApplication
@EnableConfigurationProperties(ConsoleProperties.class)
@Import({ApiTokenFilter.class, ConsoleHandover.class, ConsoleHandoverFilter.class,
        ConsoleHandoverController.class, GlobalExceptionHandler.class})
public class QuickDeployApplication {

    public static void main(String[] args) {
        SpringApplication.run(QuickDeployApplication.class, args);
    }
}
