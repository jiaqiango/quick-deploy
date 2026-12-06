package com.example.quickdeploy.wire;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;

/** HTTPS client for the console's encrypted API. Files are transferred as authenticated records. */
public final class EncryptedApiClient {
    private final HttpClient http;
    private final ObjectMapper json = new ObjectMapper();

    public EncryptedApiClient() {
        this(HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build());
    }

    public EncryptedApiClient(HttpClient http) {
        this.http = http;
    }

    public record Call(String baseUrl, String method, String target, String apiToken, String adminToken,
                       String jsonBody, Path uploadFile, Duration timeout) {}

    public ApiEnvelope.Response exchange(Call call, OutputStream output)
            throws IOException, InterruptedException, GeneralSecurityException {
        String base = httpsBase(call.baseUrl());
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
                return send(base, getKey(base), envelope, encryptedBody, call.timeout(), output);
            } catch (ApiEnvelope.KeyChanged e) {
                return send(base, getKey(base), envelope, encryptedBody, call.timeout(), output);
            }
        } finally {
            Files.deleteIfExists(encryptedBody);
        }
    }

    private ApiEnvelope.Response send(String base, ApiEnvelope.PublicMaterial key, ApiEnvelope.Request envelope,
                                      Path encryptedBody, Duration timeout, OutputStream output)
            throws IOException, InterruptedException, GeneralSecurityException {
        var request = new ApiEnvelope.Request(envelope.id(), Instant.now().getEpochSecond(), envelope.method(),
                envelope.target(), envelope.apiToken(), envelope.adminToken(), envelope.contentType(),
                envelope.fileName(), envelope.requestKey(), envelope.responseKey());
        var metadata = new ByteArrayOutputStream();
        ApiEnvelope.writeRequest(metadata, key, request);
        HttpRequest upload = HttpRequest.newBuilder(URI.create(base + ApiEnvelope.EXCHANGE_PATH))
                .timeout(timeout).header("Content-Type", ApiEnvelope.MEDIA_TYPE)
                .POST(HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofByteArray(metadata.toByteArray()),
                        HttpRequest.BodyPublishers.ofFile(encryptedBody))).build();
        var response = http.send(upload, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream payload = response.body()) {
            if (response.statusCode() == 409 && "required".equals(response.headers()
                    .firstValue("X-Quick-Deploy-Key-Refresh").orElse(null))) {
                throw new ApiEnvelope.KeyChanged();
            }
            if (response.statusCode() != 200 || !response.headers().firstValue("Content-Type").orElse("").equalsIgnoreCase(ApiEnvelope.MEDIA_TYPE)) {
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

    private ApiEnvelope.PublicMaterial getKey(String base) throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(base + ApiEnvelope.KEY_PATH))
                .timeout(Duration.ofSeconds(15)).GET().build();
        var reply = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream stream = reply.body()) {
            if (reply.statusCode() != 200) throw new IOException("Console key endpoint returned HTTP " + reply.statusCode());
            byte[] document = stream.readNBytes(8_193);
            if (document.length > 8_192) throw new IOException("Console key document exceeds size limit");
            ApiEnvelope.PublicMaterial key = json.readValue(document, ApiEnvelope.PublicMaterial.class);
            if (key == null || key.keyId() == null || key.publicKey() == null) throw new IOException("Invalid console key document");
            return key;
        }
    }

    private static InputStream body(Call call) throws IOException {
        if (call.uploadFile() != null) return Files.newInputStream(call.uploadFile());
        return new ByteArrayInputStream(call.jsonBody() == null ? new byte[0] : call.jsonBody().getBytes(StandardCharsets.UTF_8));
    }

    private static String httpsBase(String base) {
        URI uri = URI.create(base);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Supply the console's HTTPS base URL");
        }
        return base.replaceFirst("/+$", "");
    }
}
