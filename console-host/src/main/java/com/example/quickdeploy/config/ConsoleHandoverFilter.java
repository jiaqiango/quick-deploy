package com.example.quickdeploy.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import java.io.IOException;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
public class ConsoleHandoverFilter extends OncePerRequestFilter {
    private final ConsoleHandover handover;

    public ConsoleHandoverFilter(ConsoleHandover handover) {
        this.handover = handover;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        boolean api = UrlPathHelper.defaultInstance.getPathWithinApplication(request).startsWith("/api/");
        if (api) {
            try {
                if (!handover.enterApiRequest()) {
                    response.sendError(503, "Console is shutting down");
                    return;
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                response.sendError(503, "Console is shutting down");
                return;
            }
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (api) {
                handover.endRequest();
            }
        }
    }
}
