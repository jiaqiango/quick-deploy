package com.example.quickdeploy.wire;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Terminal and script entry point for the encrypted console API. */
public final class ApiCli {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OPTIONS = Set.of("--base-url", "--method", "--path", "--json", "--upload", "--output", "--timeout");

    private ApiCli() {}

    record Command(String baseUrl, String method, String target, String apiToken, String adminToken,
                   String jsonBody, String uploadFile, String outputFile, Integer timeoutSeconds) {}

    record Result(int status, String contentType, String body) {}

    public static void main(String[] args) {
        try {
            if (args.length == 1 && "--help".equals(args[0])) {
                System.out.println("Usage: java -jar quick-deploy-api-client.jar [--base-url URL] --method METHOD --path /api/... "
                        + "[--json JSON | --upload FILE] [--output FILE] [--timeout SECONDS]");
                System.out.println("Environment: QUICK_DEPLOY_BASE_URL, QUICK_DEPLOY_API_TOKEN, QUICK_DEPLOY_PLUGIN_ADMIN_TOKEN");
                System.out.println("Scripts can pass a JSON command on standard input with no arguments.");
                return;
            }
            boolean script = args.length == 0;
            Command command = script ? JSON.readValue(System.in, Command.class) : options(args);
            Result result = execute(command);
            if (script) {
                // ASCII JSON keeps the script protocol portable across Windows console code pages.
                var writer = JSON.writer().with(com.fasterxml.jackson.core.json.JsonWriteFeature.ESCAPE_NON_ASCII.mappedFeature());
                System.out.println(writer.writeValueAsString(result));
            } else {
                if (result.body() != null) System.out.println(result.body());
                if (result.status() < 200 || result.status() >= 300) System.exit(1);
            }
        } catch (Exception e) {
            System.err.println(e.getMessage() == null ? "Console API request failed" : e.getMessage());
            System.exit(2);
        }
    }

    private static Result execute(Command command) throws Exception {
        if (command == null || command.baseUrl() == null || command.method() == null || command.target() == null) {
            throw new IllegalArgumentException("Console URL, method and target are required");
        }
        Duration timeout = Duration.ofSeconds(command.timeoutSeconds() == null ? 900 : command.timeoutSeconds());
        var call = new EncryptedApiClient.Call(command.baseUrl(), command.method(), command.target(),
                command.apiToken(), command.adminToken(), command.jsonBody(),
                command.uploadFile() == null ? null : Path.of(command.uploadFile()), timeout);
        var client = new EncryptedApiClient();
        if (command.outputFile() == null) {
            var output = new ByteArrayOutputStream();
            ApiEnvelope.Response response = client.exchange(call, output);
            return new Result(response.status(), response.contentType(), output.toString(StandardCharsets.UTF_8));
        }
        Path target = Path.of(command.outputFile()).toAbsolutePath();
        Path staged = Files.createTempFile(target.getParent(), ".qd-response-", ".tmp");
        try {
            ApiEnvelope.Response response;
            try (OutputStream output = Files.newOutputStream(staged)) {
                response = client.exchange(call, output);
            }
            if (response.status() >= 200 && response.status() < 300) {
                Files.move(staged, target, StandardCopyOption.REPLACE_EXISTING);
                return new Result(response.status(), response.contentType(), null);
            }
            return new Result(response.status(), response.contentType(), Files.readString(staged));
        } finally {
            Files.deleteIfExists(staged);
        }
    }

    private static Command options(String[] args) throws IOException {
        Map<String, String> values = new HashMap<>();
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 == args.length || !OPTIONS.contains(args[i])) throw new IllegalArgumentException("Invalid option: " + args[i]);
            values.put(args[i], args[i + 1]);
        }
        String data = values.get("--json");
        if (data != null && data.startsWith("@")) data = Files.readString(Path.of(data.substring(1)));
        return new Command(values.getOrDefault("--base-url", System.getenv("QUICK_DEPLOY_BASE_URL")),
                values.getOrDefault("--method", "GET"), values.get("--path"),
                System.getenv("QUICK_DEPLOY_API_TOKEN"), System.getenv("QUICK_DEPLOY_PLUGIN_ADMIN_TOKEN"),
                data, values.get("--upload"), values.get("--output"), Integer.parseInt(values.getOrDefault("--timeout", "900")));
    }
}
