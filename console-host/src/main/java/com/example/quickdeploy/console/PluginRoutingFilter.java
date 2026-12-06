package com.example.quickdeploy.console;

import com.example.quickdeploy.common.ApiResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.MediaType;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;

class PluginRoutingFilter extends OncePerRequestFilter {
    private final PluginManager plugins;
    private final ObjectMapper json;

    PluginRoutingFilter(PluginManager plugins, ObjectMapper json) {
        this.plugins = plugins;
        this.json = json;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        for (PluginDefinition plugin : PluginDefinition.values()) {
            if (plugin.ownsApi(path)) {
                try (var access = plugins.access(plugin)) {
                    if (access == null) {
                        response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                        json.writeValue(response.getOutputStream(), ApiResponse.fail(503, plugin.label + "插件尚未启用"));
                    } else {
                        access.servlet().service(request, response);
                    }
                }
                return;
            }
        }
        chain.doFilter(request, response);
    }

    @Configuration(proxyBeanMethods = false)
    static class Registration {
        @Bean
        FilterRegistrationBean<PluginRoutingFilter> pluginRouting(PluginManager plugins, ObjectMapper json) {
            var filter = new FilterRegistrationBean<>(new PluginRoutingFilter(plugins, json));
            filter.addUrlPatterns("/*");
            filter.setOrder(Ordered.HIGHEST_PRECEDENCE + 30);
            // The current MVC APIs complete synchronously. Background work uses PluginWork instead.
            filter.setAsyncSupported(false);
            return filter;
        }
    }
}
