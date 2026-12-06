package com.example.quickdeploy.spi;

/**
 * Entry point named in META-INF/services. The configuration is loaded into
 * this release's private Spring MVC context.
 */
public interface ConsolePlugin {
    Class<?> configuration();
}
