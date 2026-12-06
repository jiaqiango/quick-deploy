package com.example.quickdeploy.wire;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class EncryptedRecordsTest {
    @Test
    void decryptsRfc8188Section31Vector() throws IOException {
        var decoder = Base64.getUrlDecoder();
        byte[] key = decoder.decode("yqdlZ-tYemfogSmv7Ws5PQ");
        byte[] encoded = decoder.decode("I1BsxtFttlv3u_Oo94xnmwAAEAAA-NAVub2qFgBEuQKRapoZu-IxkIva3MEB1PD-ly8Thjg");
        try (var decrypted = EncryptedRecords.decrypt(new ByteArrayInputStream(encoded), key, 1000)) {
            assertEquals("I am the walrus", new String(decrypted.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void completesMultiRecordMessagesAndDetectsCorruptionAndTruncation() throws IOException {
        byte[] key = ApiEnvelope.random(16);
        byte[] plaintext = ApiEnvelope.random(150_000);
        var output = new ByteArrayOutputStream();
        EncryptedRecords.encrypt(new ByteArrayInputStream(plaintext), output, key, plaintext.length);
        byte[] encoded = output.toByteArray();
        assertArrayEquals(plaintext, read(encoded, key, plaintext.length));
        assertThrows(EncryptedRecords.SizeLimit.class, () -> read(encoded, key, plaintext.length - 1));
        assertThrows(IOException.class, () -> read(Arrays.copyOf(encoded, encoded.length - 1), key, plaintext.length));
        assertThrows(IOException.class, () -> read(Arrays.copyOf(encoded, encoded.length + 1), key, plaintext.length));
        encoded[encoded.length - 5] ^= 1;
        assertThrows(IOException.class, () -> read(encoded, key, plaintext.length));
    }

    private static byte[] read(byte[] data, byte[] key, long limit) throws IOException {
        try (var decrypted = EncryptedRecords.decrypt(new ByteArrayInputStream(data), key, limit)) {
            return decrypted.readAllBytes();
        }
    }
}
