package com.example.quickdeploy.wire;

import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import javax.crypto.spec.SecretKeySpec;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Versioned application envelope shared by the host and the bundled API client. */
public final class ApiEnvelope {
    public static final String KEY_PATH = "/api/secure/key";
    public static final String EXCHANGE_PATH = "/api/secure/exchange";
    public static final String MEDIA_TYPE = "application/vnd.quick-deploy.encrypted.v1";
    public static final long MAX_BODY_BYTES = 500L * 1024 * 1024;
    private static final int MAX_METADATA_BYTES = 32 * 1024;
    private static final String TYPE = "quick-deploy-request-v1";
    private static final String ALGORITHM = "RSA-OAEP-256";
    private static final String ENCRYPTION = "A256GCM";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();
    private static final OAEPParameterSpec OAEP = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);

    private ApiEnvelope() {}

    public record PublicMaterial(String keyId, String publicKey) {}

    public record Request(String id, long issuedAt, String method, String target, String apiToken,
                          String adminToken, String contentType, String fileName,
                          String requestKey, String responseKey) {
        public byte[] requestIkm() throws IOException { return decode(requestKey, 16); }
        public byte[] responseIkm() throws IOException { return decode(responseKey, 16); }
        public byte[] requestId() throws IOException { return decode(id, 16); }
    }

    public record Response(int status, String contentType, String contentDisposition) {}

    private record Header(String alg, String enc, String typ, String kid) {}

    public static final class KeyChanged extends IOException {
        public KeyChanged() { super("Console encryption key changed"); }
    }

    public static KeyPair generateKeyPair() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        return generator.generateKeyPair();
    }

    public static PublicMaterial publicMaterial(KeyPair pair) throws GeneralSecurityException {
        byte[] encoded = pair.getPublic().getEncoded();
        return new PublicMaterial(encode(MessageDigest.getInstance("SHA-256").digest(encoded)), encode(encoded));
    }

    public static void writeRequest(OutputStream output, PublicMaterial key, Request request)
            throws IOException, GeneralSecurityException {
        String header = encode(JSON.writeValueAsBytes(new Header(ALGORITHM, ENCRYPTION, TYPE, key.keyId())));
        byte[] cek = random(32);
        byte[] iv = random(12);
        Key publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(DECODER.decode(key.publicKey())));
        byte[] wrapped = rsa(Cipher.ENCRYPT_MODE, publicKey, cek);
        byte[] ciphertextAndTag = gcm(Cipher.ENCRYPT_MODE, cek, iv, header).doFinal(JSON.writeValueAsBytes(request));
        int tagOffset = ciphertextAndTag.length - 16;
        String compact = header + "." + encode(wrapped) + "." + encode(iv) + "."
                + encode(java.util.Arrays.copyOf(ciphertextAndTag, tagOffset)) + "."
                + encode(java.util.Arrays.copyOfRange(ciphertextAndTag, tagOffset, ciphertextAndTag.length));
        writeMetadata(output, compact.getBytes(StandardCharsets.US_ASCII));
    }

    public static Request readRequest(InputStream input, KeyPair pair, PublicMaterial material)
            throws IOException, GeneralSecurityException {
        String[] parts = new String(readMetadata(input), StandardCharsets.US_ASCII).split("\\.", -1);
        if (parts.length != 5) throw new IOException("Invalid request envelope");
        Header header = JSON.readValue(DECODER.decode(parts[0]), Header.class);
        if (header == null || !ALGORITHM.equals(header.alg()) || !ENCRYPTION.equals(header.enc()) || !TYPE.equals(header.typ())) {
            throw new IOException("Unsupported request envelope");
        }
        if (!material.keyId().equals(header.kid())) throw new KeyChanged();
        var rsa = (RSAPublicKey) pair.getPublic();
        int wrappedLength = (rsa.getModulus().bitLength() + 7) / 8;
        byte[] cek = rsa(Cipher.DECRYPT_MODE, pair.getPrivate(), decode(parts[1], wrappedLength));
        if (cek.length != 32) throw new IOException("Invalid content encryption key");
        byte[] ciphertext = DECODER.decode(parts[3]);
        byte[] tag = decode(parts[4], 16);
        byte[] combined = java.util.Arrays.copyOf(ciphertext, ciphertext.length + tag.length);
        System.arraycopy(tag, 0, combined, ciphertext.length, tag.length);
        return JSON.readValue(gcm(Cipher.DECRYPT_MODE, cek, decode(parts[2], 12), parts[0]).doFinal(combined), Request.class);
    }

    public static void writeResponse(OutputStream output, Response response) throws IOException {
        writeMetadata(output, JSON.writeValueAsBytes(response));
    }

    public static Response readResponse(InputStream input) throws IOException {
        return JSON.readValue(readMetadata(input), Response.class);
    }

    private static void writeMetadata(OutputStream output, byte[] bytes) throws IOException {
        if (bytes.length == 0 || bytes.length > MAX_METADATA_BYTES) throw new IOException("Envelope metadata exceeds size limit");
        new DataOutputStream(output).writeInt(bytes.length);
        output.write(bytes);
    }

    private static byte[] readMetadata(InputStream input) throws IOException {
        int length = new DataInputStream(input).readInt();
        if (length < 1 || length > MAX_METADATA_BYTES) throw new IOException("Invalid metadata length");
        byte[] bytes = input.readNBytes(length);
        if (bytes.length != length) throw new EOFException("Incomplete envelope metadata");
        return bytes;
    }

    private static byte[] rsa(int mode, Key key, byte[] bytes) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        cipher.init(mode, key, OAEP);
        return cipher.doFinal(bytes);
    }

    private static Cipher gcm(int mode, byte[] key, byte[] iv, String header) throws GeneralSecurityException {
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        cipher.updateAAD(header.getBytes(StandardCharsets.US_ASCII));
        return cipher;
    }

    public static String randomId() {
        return encode(random(16));
    }

    static byte[] random(int length) {
        byte[] bytes = new byte[length];
        RANDOM.nextBytes(bytes);
        return bytes;
    }

    private static String encode(byte[] bytes) { return ENCODER.encodeToString(bytes); }

    private static byte[] decode(String value, int length) throws IOException {
        if (value == null) throw new IOException("Missing encoded value");
        byte[] decoded;
        try {
            decoded = DECODER.decode(value);
        } catch (IllegalArgumentException e) {
            throw new IOException("Malformed encoded value", e);
        }
        if (decoded.length != length || !encode(decoded).equals(value)) throw new IOException("Invalid encoded value");
        return decoded;
    }
}
