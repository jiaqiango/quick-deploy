package com.example.quickdeploy.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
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
        Rejection rejection = authorize(path, request.getMethod(), request.getHeader(TOKEN_HEADER),
                request.getHeader(PLUGIN_ADMIN_HEADER));
        if (rejection != null) {
            deny(response, rejection);
            return;
        }
        filterChain.doFilter(request, response);
    }

    public record Rejection(int status, String message) {}

    public Rejection authorize(String path, String method, String apiToken, String adminToken) {
        String configuredToken = trimToken(properties.getApiToken());
        if (path.startsWith("/api/") && StringUtils.hasText(configuredToken) && !matches(configuredToken, apiToken)) {
            return new Rejection(401, "Unauthorized: invalid or missing X-Deploy-Token");
        }
        String configuredAdminToken = trimToken(properties.getPluginAdminToken());
        if ((path.equals(PLUGIN_ADMIN_PATH) || path.startsWith(PLUGIN_ADMIN_PATH + "/"))
                && "POST".equals(method) && !matches(configuredAdminToken, adminToken)) {
            return new Rejection(403, "Plugin changes require a configured X-Plugin-Admin-Token");
        }
        return null;
    }

    private static String trimToken(String token) {
        return token == null ? "" : token.trim();
    }

    private static boolean matches(String configured, String provided) {
        return StringUtils.hasText(configured) && provided != null && MessageDigest.isEqual(
                configured.getBytes(StandardCharsets.UTF_8), provided.getBytes(StandardCharsets.UTF_8));
    }

    private static void deny(HttpServletResponse response, Rejection rejection) throws IOException {
        response.setStatus(rejection.status());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write("{\"code\":" + rejection.status() + ",\"message\":\"" + rejection.message() + "\",\"data\":null}");
    }
}
