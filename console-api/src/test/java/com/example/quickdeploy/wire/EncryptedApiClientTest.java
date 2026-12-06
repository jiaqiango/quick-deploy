package com.example.quickdeploy.wire;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLParameters;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;

import static org.junit.jupiter.api.Assertions.*;

class EncryptedApiClientTest {

    @TempDir
    Path temp;

    @Test
    void acceptsHttpAndHttpsBaseUrlsAndRejectsInvalidOnes() {
        assertEquals("http://127.0.0.1:9090", EncryptedApiClient.normalizeBase("http://127.0.0.1:9090/"));
        assertEquals("https://deploy.example.internal/sub",
                EncryptedApiClient.normalizeBase("https://deploy.example.internal/sub///"));

        assertThrows(IllegalArgumentException.class, () -> EncryptedApiClient.normalizeBase("ftp://example.com"));
        assertThrows(IllegalArgumentException.class, () -> EncryptedApiClient.normalizeBase("http://user:pass@127.0.0.1:9090"));
        assertThrows(IllegalArgumentException.class, () -> EncryptedApiClient.normalizeBase("https://example.com?a=1"));
        assertThrows(IllegalArgumentException.class, () -> EncryptedApiClient.normalizeBase("https://example.com#frag"));
    }

    @Test
    void resolvesCanonicalBaseAfterKeyRedirect() {
        assertEquals("https://host/sub", EncryptedApiClient.resolveRedirectedBase(
                "http://host/sub", URI.create("https://host/sub/api/secure/key")));
        assertEquals("http://host/sub", EncryptedApiClient.resolveRedirectedBase(
                "http://host/sub", URI.create("https://sso.example/login")));
        assertEquals("http://host/sub", EncryptedApiClient.resolveRedirectedBase(
                "http://host/sub", URI.create("https://host/sub/api/secure/key?token=1")));
    }

    @Test
    void matchesEncryptedMediaTypeWithOptionalParameters() {
        assertTrue(EncryptedApiClient.isEncryptedMediaType(ApiEnvelope.MEDIA_TYPE));
        assertTrue(EncryptedApiClient.isEncryptedMediaType("Application/Vnd.Quick-Deploy.Encrypted.V1; charset=utf-8"));
        assertFalse(EncryptedApiClient.isEncryptedMediaType("application/json"));
        assertFalse(EncryptedApiClient.isEncryptedMediaType(null));
    }

    @Test
    void defaultSslContextIgnoresSelfSignedAndHostnameMismatch() throws Exception {
        Path keystore = temp.resolve("mismatch.p12");
        Process keytool = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=wrong.example.invalid", "-validity", "1",
                "-keystore", keystore.toString(), "-storetype", "PKCS12",
                "-storepass", "changeit", "-keypass", "changeit"
        ).redirectErrorStream(true).start();
        assertEquals(0, keytool.waitFor(), () -> {
            try {
                return new String(keytool.getInputStream().readAllBytes());
            } catch (Exception e) {
                return e.getMessage();
            }
        });

        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(keystore)) {
            ks.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, "changeit".toCharArray());
        SSLContext serverCtx = SSLContext.getInstance("TLS");
        serverCtx.init(kmf.getKeyManagers(), null, null);

        SSLContext clientCtx = EncryptedApiClient.defaultSslContext();
        SSLEngine client = clientCtx.createSSLEngine("127.0.0.1", 9090);
        client.setUseClientMode(true);
        SSLParameters params = client.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        client.setSSLParameters(params);

        SSLEngine server = serverCtx.createSSLEngine();
        server.setUseClientMode(false);

        runHandshake(client, server);
        assertEquals("wrong.example.invalid",
                client.getSession().getPeerPrincipal().getName().replaceFirst("^CN=", ""));
    }

    private static void runHandshake(SSLEngine client, SSLEngine server) throws Exception {
        ByteBuffer empty = ByteBuffer.allocate(0);
        ByteBuffer cToS = ByteBuffer.allocate(client.getSession().getPacketBufferSize() * 2);
        ByteBuffer sToC = ByteBuffer.allocate(server.getSession().getPacketBufferSize() * 2);
        cToS.flip();
        sToC.flip();
        ByteBuffer cIn = ByteBuffer.allocate(client.getSession().getApplicationBufferSize());
        ByteBuffer sIn = ByteBuffer.allocate(server.getSession().getApplicationBufferSize());

        client.beginHandshake();
        server.beginHandshake();

        for (int step = 0; step < 64; step++) {
            SSLEngineResult.HandshakeStatus cs = client.getHandshakeStatus();
            SSLEngineResult.HandshakeStatus ss = server.getHandshakeStatus();
            if (isDone(cs) && isDone(ss)) {
                return;
            }
            stepEngine(client, empty, cToS, sToC, cIn);
            stepEngine(server, empty, sToC, cToS, sIn);
        }
        fail("SSL handshake did not finish");
    }

    private static boolean isDone(SSLEngineResult.HandshakeStatus status) {
        return status == SSLEngineResult.HandshakeStatus.FINISHED
                || status == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING;
    }

    private static void stepEngine(SSLEngine engine, ByteBuffer empty, ByteBuffer outNet,
                                   ByteBuffer inNet, ByteBuffer appIn) throws Exception {
        switch (engine.getHandshakeStatus()) {
            case NEED_WRAP -> {
                outNet.compact();
                engine.wrap(empty, outNet);
                outNet.flip();
            }
            case NEED_UNWRAP -> {
                if (inNet.hasRemaining()) {
                    appIn.clear();
                    SSLEngineResult res = engine.unwrap(inNet, appIn);
                    if (res.getHandshakeStatus() == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                        runTasks(engine);
                    }
                }
            }
            case NEED_TASK -> runTasks(engine);
            default -> {}
        }
    }

    private static void runTasks(SSLEngine engine) {
        for (Runnable task; (task = engine.getDelegatedTask()) != null; ) {
            task.run();
        }
    }
}
