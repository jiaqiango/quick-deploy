package com.example.quickdeploy.console.secure;

import com.example.quickdeploy.common.ApiResponse;
import com.example.quickdeploy.config.ApiTokenFilter;
import com.example.quickdeploy.wire.ApiEnvelope;
import com.example.quickdeploy.wire.EncryptedRecords;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SequenceInputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Locale;
import java.util.Set;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 5)
final class SecureApiFilter extends OncePerRequestFilter {
    private static final Logger log = LoggerFactory.getLogger(SecureApiFilter.class);
    private static final Set<String> METHODS = Set.of("GET", "POST", "DELETE");

    private final ApiTokenFilter tokens;
    private final ObjectMapper json;
    private final KeyPair keyPair;
    private final ApiEnvelope.PublicMaterial publicKey;
    private final ReplayWindow replay = new ReplayWindow();

    SecureApiFilter(ApiTokenFilter tokens, ObjectMapper json) throws GeneralSecurityException {
        this.tokens = tokens;
        this.json = json;
        keyPair = ApiEnvelope.generateKeyPair();
        publicKey = ApiEnvelope.publicMaterial(keyPair);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
        if (ApiEnvelope.KEY_PATH.equals(path) && "GET".equals(request.getMethod())) {
            response.setHeader("Cache-Control", "no-store");
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
            json.writeValue(response.getOutputStream(), publicKey);
        } else if (ApiEnvelope.EXCHANGE_PATH.equals(path) && "POST".equals(request.getMethod())) {
            if (!isEncryptedMediaType(request.getContentType()) || request.getQueryString() != null) {
                log.warn("Rejected encrypted exchange with unsupported Content-Type or query string");
                reject(response, 415);
            } else {
                exchange(request, response, chain);
            }
        } else if (path.equals("/api") || path.startsWith("/api/")) {
            log.debug("Rejected unencrypted API request for {}", path);
            reject(response, 415);
        } else {
            chain.doFilter(request, response);
        }
    }

    private void exchange(HttpServletRequest outer, HttpServletResponse response, FilterChain chain) throws IOException {
        var input = outer.getInputStream();
        ApiEnvelope.Request envelope;
        byte[] replyKey;
        try {
            envelope = ApiEnvelope.readRequest(input, keyPair, publicKey);
            if (envelope == null) throw new IOException("Missing envelope");
            replyKey = envelope.responseIkm();
        } catch (ApiEnvelope.KeyChanged e) {
            log.debug("Encrypted request used an outdated keyId");
            response.setHeader("X-Quick-Deploy-Key-Refresh", "required");
            reject(response, 409);
            return;
        } catch (IOException | GeneralSecurityException | IllegalArgumentException e) {
            log.warn("Rejected malformed encrypted request envelope ({})", e.getClass().getSimpleName());
            reject(response, 400);
            return;
        }

        final URI target;
        final byte[] requestKey;
        try {
            target = validateTarget(envelope);
            envelope.requestId();
            requestKey = envelope.requestIkm();
            if (MessageDigest.isEqual(requestKey, replyKey)) throw new IllegalArgumentException("Keys must be distinct");
        } catch (IOException | IllegalArgumentException e) {
            log.warn("Rejected encrypted request metadata ({})", e.getClass().getSimpleName());
            error(response, replyKey, 400, "Invalid encrypted request metadata");
            return;
        }

        var denial = tokens.authorize(target.getPath(), envelope.method(), envelope.apiToken(), envelope.adminToken());
        if (denial != null) {
            log.warn("Rejected encrypted request path={} method={} status={} tokenProvided={}",
                    target.getPath(), envelope.method(), denial.status(),
                    envelope.apiToken() != null && !envelope.apiToken().isEmpty());
            error(response, replyKey, denial.status(), denial.message());
            return;
        }
        int replayStatus = replay.accept(envelope.id(), envelope.issuedAt(), Instant.now().getEpochSecond());
        if (replayStatus != 200) {
            log.warn("Rejected encrypted request path={} replayStatus={}", target.getPath(), replayStatus);
            String message = switch (replayStatus) {
                case 409 -> "Encrypted request was already accepted";
                case 429 -> "Encrypted request capacity exceeded";
                default -> "Encrypted request timestamp is outside the permitted window";
            };
            error(response, replyKey, replayStatus, message);
            return;
        }

        Path body = Files.createTempFile("qd-request-", ".tmp");
        try {
            try (InputStream decrypted = EncryptedRecords.decrypt(input, requestKey, ApiEnvelope.MAX_BODY_BYTES);
                 OutputStream verified = Files.newOutputStream(body)) {
                decrypted.transferTo(verified);
                if (envelope.contentType() == null && Files.size(body) != 0) throw new IOException("Unexpected body");
            } catch (EncryptedRecords.SizeLimit e) {
                log.warn("Rejected encrypted request exceeding size limit for {}", target.getPath());
                error(response, replyKey, 413, "Encrypted request exceeds the body limit");
                return;
            } catch (IOException e) {
                log.warn("Rejected invalid encrypted request body for {} ({})", target.getPath(), e.getClass().getSimpleName());
                error(response, replyKey, 400, "Invalid encrypted request body");
                return;
            }
            dispatch(outer, response, chain, envelope, target, body, replyKey);
        } finally {
            Files.deleteIfExists(body);
        }
    }

    private void dispatch(HttpServletRequest outer, HttpServletResponse response, FilterChain chain,
                          ApiEnvelope.Request envelope, URI target, Path body, byte[] key) throws IOException {
        Path reply = Files.createTempFile("qd-response-", ".tmp");
        try {
            ApiEnvelope.Response metadata;
            try (var request = new DecryptedRequest(outer, envelope, target, body);
                 var captured = new CapturedResponse(response, reply)) {
                chain.doFilter(request, captured);
                boolean hasBody = captured.hasBody();
                if (captured.exceeded()) {
                    error(response, key, 413, "Response exceeds the encrypted body limit");
                    return;
                }
                metadata = captured.envelope();
                if (metadata.status() >= 400 && !hasBody) {
                    error(response, key, metadata.status(), "Console API request failed");
                    return;
                }
            } catch (IOException | ServletException | RuntimeException e) {
                if (response.isCommitted()) throw new IOException("Encrypted response could not be completed", e);
                log.warn("Console handler failed during encrypted dispatch ({})", e.getClass().getSimpleName());
                error(response, key, 500, "Console API request failed");
                return;
            }
            try (InputStream plaintext = Files.newInputStream(reply)) {
                writeEncrypted(response, key, metadata, plaintext);
            }
        } finally {
            Files.deleteIfExists(reply);
        }
    }

    private static URI validateTarget(ApiEnvelope.Request envelope) {
        if (envelope.method() == null || !METHODS.contains(envelope.method()) || envelope.target() == null) {
            throw new IllegalArgumentException("Invalid method or target");
        }
        URI uri = URI.create(envelope.target());
        String path = uri.getRawPath();
        if (uri.isAbsolute() || uri.getRawAuthority() != null || uri.getRawFragment() != null || path == null
                || !path.matches("/api(?:/[a-zA-Z0-9_-]+)+/?")
                || path.equals("/api/secure") || path.startsWith("/api/secure/")) {
            throw new IllegalArgumentException("Invalid API path");
        }
        if (envelope.fileName() != null) {
            String name = envelope.fileName();
            if (!"POST".equals(envelope.method()) || !"application/octet-stream".equals(envelope.contentType())
                    || name.isBlank() || name.length() > 255 || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0
                    || name.chars().anyMatch(Character::isISOControl) || ".".equals(name) || "..".equals(name)) {
                throw new IllegalArgumentException("Invalid upload metadata");
            }
        } else if (envelope.contentType() != null && !"application/json".equals(envelope.contentType())) {
            throw new IllegalArgumentException("Invalid logical content type");
        }
        return uri;
    }

    private void error(HttpServletResponse response, byte[] key, int status, String message) throws IOException {
        byte[] payload = json.writeValueAsBytes(ApiResponse.fail(status, message));
        writeEncrypted(response, key, new ApiEnvelope.Response(status, MediaType.APPLICATION_JSON_VALUE, null),
                new ByteArrayInputStream(payload));
    }

    private static void writeEncrypted(HttpServletResponse response, byte[] key, ApiEnvelope.Response metadata,
                                       InputStream body) throws IOException {
        var header = new ByteArrayOutputStream();
        ApiEnvelope.writeResponse(header, metadata);
        response.setStatus(200);
        response.setHeader("Cache-Control", "no-store");
        response.setContentType(ApiEnvelope.MEDIA_TYPE);
        try (InputStream contents = new SequenceInputStream(new ByteArrayInputStream(header.toByteArray()), body)) {
            EncryptedRecords.encrypt(contents, response.getOutputStream(), key, ApiEnvelope.MAX_BODY_BYTES + 32_772);
        }
    }

    private static boolean isEncryptedMediaType(String contentType) {
        if (contentType == null) return false;
        int semicolon = contentType.indexOf(';');
        String essence = (semicolon >= 0 ? contentType.substring(0, semicolon) : contentType).trim().toLowerCase(Locale.ROOT);
        return ApiEnvelope.MEDIA_TYPE.equals(essence);
    }

    private static void reject(HttpServletResponse response, int status) {
        response.setStatus(status);
        response.setHeader("Cache-Control", "no-store");
        response.setContentLength(0);
    }
}
