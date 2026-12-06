package com.example.quickdeploy.controller;

import com.example.quickdeploy.config.ConsoleHandover;
import com.example.quickdeploy.config.ConsoleProperties;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

@RestController
@RequestMapping("/internal/self-update")
public class ConsoleHandoverController {
    private final ConsoleHandover handover;
    private final ConsoleProperties properties;

    public ConsoleHandoverController(ConsoleHandover handover, ConsoleProperties properties) {
        this.handover = handover;
        this.properties = properties;
    }

    private static boolean isDirectLoopback(HttpServletRequest request) {
        if (request.getHeader("X-Forwarded-For") != null) return false;
        String addr = request.getRemoteAddr();
        return "127.0.0.1".equals(addr) || "0:0:0:0:0:0:0:1".equals(addr) || "::1".equals(addr);
    }

    @GetMapping("/ready")
    public ResponseEntity<String> ready(HttpServletRequest request) {
        if (!isDirectLoopback(request)) {
            return ResponseEntity.status(403).body("Forbidden");
        }
        return ResponseEntity.status(handover.isReady() ? 200 : 503).body("quick-deploy");
    }

    @PostMapping("/{action}")
    public ResponseEntity<String> command(@PathVariable String action,
            @RequestHeader(value = "X-Handover-Secret", defaultValue = "") String secret,
            HttpServletRequest request) {
        String expected = properties.getHandoverSecret();
        if (expected.isBlank()
                || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), secret.getBytes(StandardCharsets.UTF_8))
                || !isDirectLoopback(request)) {
            return ResponseEntity.status(403).body("Forbidden");
        }
        return switch (action) {
            case "pause" -> { handover.pause(); yield ResponseEntity.ok("paused"); }
            case "activate" -> handover.activate()
                    ? ResponseEntity.ok("active")
                    : ResponseEntity.status(409).body("aborted");
            case "idle" -> ResponseEntity.status(handover.idle() ? 200 : 409).body("idle");
            default -> ResponseEntity.notFound().build();
        };
    }
}
