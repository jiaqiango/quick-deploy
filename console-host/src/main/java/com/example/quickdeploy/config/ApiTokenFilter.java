package com.example.quickdeploy.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class ApiTokenFilter extends OncePerRequestFilter {

    private static final String TOKEN_HEADER = "X-Deploy-Token";
    private static final String PLUGIN_ADMIN_HEADER = "X-Plugin-Admin-Token";
    private static final String PLUGIN_ADMIN_PATH = "/api/console/plugins";
    private final ConsoleProperties properties;

    public ApiTokenFilter(ConsoleProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        String configuredToken = properties.getApiToken();
        if (path.startsWith("/api/") && StringUtils.hasText(configuredToken)
                && !matches(configuredToken, request.getHeader(TOKEN_HEADER))) {
            deny(response, HttpStatus.UNAUTHORIZED, "Unauthorized: invalid or missing X-Deploy-Token");
            return;
        }
        if ((path.equals(PLUGIN_ADMIN_PATH) || path.startsWith(PLUGIN_ADMIN_PATH + "/"))
                && "POST".equals(request.getMethod())
                && !matches(properties.getPluginAdminToken(), request.getHeader(PLUGIN_ADMIN_HEADER))) {
            deny(response, HttpStatus.FORBIDDEN, "Plugin changes require a configured X-Plugin-Admin-Token");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean matches(String configured, String provided) {
        return StringUtils.hasText(configured) && provided != null && MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8));
    }

    private static void deny(HttpServletResponse response, HttpStatus status, String message) throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":" + status.value() + ",\"message\":\"" + message + "\",\"data\":null}");
    }
}
