package com.example.quickdeploy.wire;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;

/** HTTP/HTTPS client for the console's encrypted API without SSL certificate verification. */
public final class EncryptedApiClient {
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();

    public EncryptedApiClient() {
        this(defaultHttpClient());
    }

    public EncryptedApiClient(HttpClient http) {
        this.http = http;
    }

    private record ResolvedKey(String base, ApiEnvelope.PublicMaterial key) {}

    public record Call(String baseUrl, String method, String target, String apiToken, String adminToken,
                       String jsonBody, Path uploadFile, Duration timeout) {}

    public ApiEnvelope.Response exchange(Call call, OutputStream output)
            throws IOException, InterruptedException, GeneralSecurityException {
        String base = normalizeBase(call.baseUrl());
        if (call.uploadFile() != null && call.jsonBody() != null) {
            throw new IllegalArgumentException("Use either a JSON body or a file upload");
        }
        String uploadName = call.uploadFile() == null ? null : call.uploadFile().getFileName().toString();
        String contentType = uploadName != null ? "application/octet-stream" : call.jsonBody() == null ? null : "application/json";
        Path encryptedBody = Files.createTempFile("quick-deploy-api-", ".encrypted");
        try {
            String uploadKey = ApiEnvelope.randomId();
            String downloadKey = ApiEnvelope.randomId();
            var envelope = new ApiEnvelope.Request(ApiEnvelope.randomId(), 0, call.method(), call.target(),
                    call.apiToken(), call.adminToken(), contentType, uploadName, uploadKey, downloadKey);
            try (InputStream input = body(call); OutputStream encrypted = Files.newOutputStream(encryptedBody)) {
                EncryptedRecords.encrypt(input, encrypted, envelope.requestIkm(), ApiEnvelope.MAX_BODY_BYTES);
            }
            try {
                return send(getKey(base), envelope, encryptedBody, call.timeout(), output);
            } catch (ApiEnvelope.KeyChanged e) {
                return send(getKey(base), envelope, encryptedBody, call.timeout(), output);
            }
        } finally {
            Files.deleteIfExists(encryptedBody);
        }
    }

    private ApiEnvelope.Response send(ResolvedKey resolved, ApiEnvelope.Request envelope,
                                      Path encryptedBody, Duration timeout, OutputStream output)
            throws IOException, InterruptedException, GeneralSecurityException {
        var request = new ApiEnvelope.Request(envelope.id(), Instant.now().getEpochSecond(), envelope.method(),
                envelope.target(), envelope.apiToken(), envelope.adminToken(), envelope.contentType(),
                envelope.fileName(), envelope.requestKey(), envelope.responseKey());
        var metadata = new ByteArrayOutputStream();
        ApiEnvelope.writeRequest(metadata, resolved.key(), request);
        HttpRequest upload = HttpRequest.newBuilder(URI.create(resolved.base() + ApiEnvelope.EXCHANGE_PATH))
                .timeout(timeout).header("Content-Type", ApiEnvelope.MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(metadata.toByteArray()),
                        HttpRequest.BodyPublishers.ofFile(encryptedBody))).build();
        var response = http.send(upload, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream payload = response.body()) {
            if (response.statusCode() == 409 && "required".equals(response.headers()
                    .firstValue("X-Quick-Deploy-Key-Refresh").orElse(null))) {
                throw new ApiEnvelope.KeyChanged();
            }
            if (response.statusCode() != 200 || !isEncryptedMediaType(response.headers().firstValue("Content-Type").orElse(null))) {
                if (response.uri() != null && !upload.uri().equals(response.uri())) {
                    throw new IOException("Console encrypted exchange was redirected to " + response.uri()
                            + " (HTTP " + response.statusCode() + ")");
                }
                throw new IOException("Console encrypted exchange returned HTTP " + response.statusCode());
            }
            try (InputStream decrypted = EncryptedRecords.decrypt(payload, request.responseIkm(), ApiEnvelope.MAX_BODY_BYTES + 32_772)) {
                ApiEnvelope.Response logical = ApiEnvelope.readResponse(decrypted);
                if (logical == null || logical.status() < 200 || logical.status() > 599) {
                    throw new IOException("Invalid response envelope");
                }
                decrypted.transferTo(output);
                return logical;
            }
        }
    }

    private ResolvedKey getKey(String base) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(base + ApiEnvelope.KEY_PATH))
                .timeout(Duration.ofSeconds(15)).GET().build();
        var reply = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream stream = reply.body()) {
            boolean redirected = reply.uri() != null && !request.uri().equals(reply.uri());
            if (reply.statusCode() != 200) {
                if (redirected) {
                    throw new IOException("Console key endpoint was redirected to " + reply.uri()
                            + " (HTTP " + reply.statusCode() + ")");
                }
                throw new IOException("Console key endpoint returned HTTP " + reply.statusCode());
            }
            byte[] document = stream.readNBytes(8_193);
            if (document.length > 8_192) throw new IOException("Console key document exceeds size limit");
            ApiEnvelope.PublicMaterial key;
            try {
                key = json.readValue(document, ApiEnvelope.PublicMaterial.class);
            } catch (IOException e) {
                if (redirected) {
                    throw new IOException("Console key endpoint was redirected to " + reply.uri()
                            + " (HTTP " + reply.statusCode() + ")", e);
                }
                throw e;
            }
            if (key == null || key.keyId() == null || key.publicKey() == null) {
                if (redirected) {
                    throw new IOException("Console key endpoint was redirected to " + reply.uri()
                            + " (HTTP " + reply.statusCode() + ")");
                }
                throw new IOException("Invalid console key document");
            }
            return new ResolvedKey(resolveRedirectedBase(base, reply.uri()), key);
        }
    }

    static String resolveRedirectedBase(String fallbackBase, URI responseUri) {
        if (responseUri == null) return fallbackBase;
        String scheme = responseUri.getScheme();
        if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                && responseUri.getRawQuery() == null && responseUri.getRawFragment() == null) {
            String text = responseUri.toString().replaceFirst("/+$", "");
            if (text.endsWith(ApiEnvelope.KEY_PATH)) {
                String prefix = text.substring(0, text.length() - ApiEnvelope.KEY_PATH.length());
                if (!prefix.isEmpty()) return prefix;
            }
        }
        return fallbackBase;
    }

    private static InputStream body(Call call) throws IOException {
        if (call.uploadFile() != null) return Files.newInputStream(call.uploadFile());
        return new ByteArrayInputStream(call.jsonBody() == null ? new byte[0] : call.jsonBody().getBytes(StandardCharsets.UTF_8));
    }

    static String normalizeBase(String base) {
        URI uri = URI.create(base);
        String scheme = uri.getScheme();
        if ((!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Supply the console's HTTP or HTTPS base URL");
        }
        return base.replaceFirst("/+$", "");
    }

    static boolean isEncryptedMediaType(String contentType) {
        if (contentType == null) return false;
        int semicolon = contentType.indexOf(';');
        String essence = (semicolon >= 0 ? contentType.substring(0, semicolon) : contentType).trim().toLowerCase(Locale.ROOT);
        return ApiEnvelope.MEDIA_TYPE.equals(essence);
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .sslContext(defaultSslContext())
                .followRedirects(HttpClient.Redirect.ALWAYS)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    static SSLContext defaultSslContext() {
        TrustManager trustAll = new X509ExtendedTrustManager() {
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType) {}
            @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {}
            @Override public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
            @Override public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {}
        };
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{ trustAll }, new SecureRandom());
            return context;
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to initialize SSL context", e);
        }
    }
}
