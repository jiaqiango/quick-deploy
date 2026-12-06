package com.example.quickdeploy.console;

import com.example.quickdeploy.spi.ConsolePlugin;
import com.example.quickdeploy.spi.PluginMvcConfiguration;
import com.example.quickdeploy.spi.PluginWork;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.CachedIntrospectionResults;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.context.support.StandardServletEnvironment;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.bind.annotation.RequestMethod;

import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.ServiceLoader;

final class PluginRuntime implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PluginRuntime.class);

    private final URLClassLoader loader;
    private final AnnotationConfigWebApplicationContext context;
    private final DispatcherServlet servlet;

    private PluginRuntime(URLClassLoader loader) {
        this.loader = loader;
        context = new AnnotationConfigWebApplicationContext();
        servlet = new DispatcherServlet(context);
        servlet.setPublishContext(false);
        servlet.setPublishEvents(false);
    }

    static PluginRuntime open(PluginDefinition plugin, PluginStore.Installed installed,
                              ConfigurableEnvironment hostEnvironment, ServletContext servletContext,
                              PluginWork work) throws Exception {
        var urls = new ArrayList<URL>();
        urls.add(installed.directory().resolve("plugin.jar").toUri().toURL());
        Path libraries = installed.directory().resolve("lib");
        if (Files.isDirectory(libraries)) {
            try (var stream = Files.list(libraries)) {
                for (Path jar : stream.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".jar")).sorted().toList()) {
                    urls.add(jar.toUri().toURL());
                }
            }
        }
        String name = plugin.id + "-" + installed.version();
        var loader = new URLClassLoader(name, urls.toArray(URL[]::new), ConsolePlugin.class.getClassLoader());
        var runtime = new PluginRuntime(loader);
        boolean opened = false;
        try {
            var providers = ServiceLoader.load(ConsolePlugin.class, loader).stream()
                    .filter(provider -> provider.type().getClassLoader() == loader).toList();
            if (providers.size() != 1) {
                throw new IllegalArgumentException("Plugin must declare one ConsolePlugin provider");
            }
            Class<?> configuration = providers.get(0).get().configuration();
            if (configuration == null || configuration.getClassLoader() != loader) {
                throw new IllegalArgumentException("Plugin configuration must belong to the plugin bundle");
            }
            var config = new PluginServletConfig(name, servletContext);
            runtime.context.setId("console-plugin:" + name);
            runtime.context.setClassLoader(loader);
            runtime.context.setEnvironment(pluginEnvironment(hostEnvironment));
            runtime.context.setServletContext(servletContext);
            runtime.context.setServletConfig(config);
            runtime.context.addBeanFactoryPostProcessor(factory -> factory.registerSingleton("pluginWork", work));
            runtime.context.register(PluginMvcConfiguration.class, configuration);
            // Refresh before init so FrameworkServlet keeps this context independent of the host's root MVC context.
            runtime.context.refresh();
            runtime.servlet.init(config);
            runtime.checkRoutes(plugin);
            opened = true;
            return runtime;
        } finally {
            if (!opened) {
                runtime.close();
            }
        }
    }

    Servlet servlet() {
        return servlet;
    }

    private void checkRoutes(PluginDefinition plugin) {
        var mappings = context.getBean(RequestMappingHandlerMapping.class).getHandlerMethods().keySet();
        for (var mapping : mappings) {
            if (mapping.getPatternValues().isEmpty() || !mapping.getPatternValues().stream().allMatch(plugin::ownsApi)) {
                throw new IllegalArgumentException("Plugin API routes must stay under " + plugin.apiPrefix);
            }
        }
        boolean hasRoot = mappings.stream().anyMatch(mapping -> mapping.getPatternValues().contains(plugin.apiPrefix)
                && (mapping.getMethodsCondition().getMethods().isEmpty()
                || mapping.getMethodsCondition().getMethods().contains(RequestMethod.GET)));
        if (!hasRoot) {
            throw new IllegalArgumentException("Plugin must serve GET " + plugin.apiPrefix);
        }
    }

    private static ConfigurableEnvironment pluginEnvironment(ConfigurableEnvironment host) {
        var environment = new StandardServletEnvironment();
        var sources = environment.getPropertySources();
        for (String name : sources.stream().map(PropertySource::getName).toList()) {
            sources.remove(name);
        }
        for (PropertySource<?> source : host.getPropertySources()) {
            if (!ConfigurationPropertySources.isAttachedConfigurationPropertySource(source)) {
                sources.addLast(source);
            }
        }
        environment.setActiveProfiles(host.getActiveProfiles());
        environment.setDefaultProfiles(host.getDefaultProfiles());
        ConfigurationPropertySources.attach(environment);
        return environment;
    }

    @Override
    public void close() {
        try {
            servlet.destroy();
        } catch (RuntimeException e) {
            log.warn("Cannot destroy servlet for {}", loader.getName(), e);
        }
        try {
            context.close();
        } catch (RuntimeException e) {
            log.warn("Cannot close context for {}", loader.getName(), e);
        } finally {
            CachedIntrospectionResults.clearClassLoader(loader);
            try {
                loader.close();
            } catch (IOException e) {
                log.warn("Cannot close classloader for {}", loader.getName(), e);
            }
        }
    }

    private record PluginServletConfig(String name, ServletContext context) implements ServletConfig {
        @Override public String getServletName() { return name; }
        @Override public ServletContext getServletContext() { return context; }
        @Override public String getInitParameter(String name) { return null; }
        @Override public Enumeration<String> getInitParameterNames() { return Collections.emptyEnumeration(); }
    }
}
