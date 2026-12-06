package com.example.quickdeploy.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

@ConfigurationProperties(prefix = "quick-deploy")
public class ConsoleProperties {
    private String apiToken = "";
    private String pluginAdminToken = "";
    private String handoverSecret = "";
    private Path consolePluginsDir = Path.of("console-plugins");
    private Path consolePluginSeedDir = Path.of("bootstrap-plugins");

    public String getApiToken() { return apiToken; }
    public void setApiToken(String value) { apiToken = value; }
    public String getPluginAdminToken() { return pluginAdminToken; }
    public void setPluginAdminToken(String value) { pluginAdminToken = value; }
    public String getHandoverSecret() { return handoverSecret; }
    public void setHandoverSecret(String value) { handoverSecret = value; }
    public Path getConsolePluginsDir() { return consolePluginsDir; }
    public void setConsolePluginsDir(Path value) { consolePluginsDir = value; }
    public Path getConsolePluginSeedDir() { return consolePluginSeedDir; }
    public void setConsolePluginSeedDir(Path value) { consolePluginSeedDir = value; }
}
