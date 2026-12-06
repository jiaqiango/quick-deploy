package com.example.quickdeploy.wire;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Objects;

/** The RFC 8188 aes128gcm content coding with no key identifier in the record header. */
public final class EncryptedRecords {
    private static final int RECORD_SIZE = 65_536;
    private static final int TAG_BYTES = 16;
    private static final int DATA_BYTES = RECORD_SIZE - TAG_BYTES - 1;

    private EncryptedRecords() {}

    public static final class SizeLimit extends IOException {
        SizeLimit() { super("Encrypted payload exceeds size limit"); }
    }

    public static void encrypt(InputStream plain, OutputStream output, byte[] ikm, long limit) throws IOException {
        byte[] salt = ApiEnvelope.random(16);
        var header = new DataOutputStream(output);
        header.write(salt);
        header.writeInt(RECORD_SIZE);
        header.writeByte(0);
        try {
            var cipher = new RecordCipher(ikm, salt);
            byte[] record = new byte[DATA_BYTES + 1];
            long total = 0;
            int length;
            do {
                length = plain.readNBytes(record, 0, DATA_BYTES);
                total += length;
                if (total > limit) throw new SizeLimit();
                record[length] = (byte) (length == DATA_BYTES ? 1 : 2);
                output.write(cipher.apply(Cipher.ENCRYPT_MODE, record, length + 1));
            } while (length == DATA_BYTES);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot encrypt payload", e);
        }
    }

    public static InputStream decrypt(InputStream source, byte[] ikm, long limit) throws IOException {
        var header = new DataInputStream(source);
        byte[] salt = header.readNBytes(16);
        if (salt.length != 16) throw new EOFException("Missing encryption salt");
        int size = header.readInt();
        if (size < 18 || size > RECORD_SIZE || header.readUnsignedByte() != 0) {
            throw new IOException("Unsupported encrypted record format");
        }
        try {
            return new RecordsInputStream(source, new RecordCipher(ikm, salt), size, limit);
        } catch (GeneralSecurityException e) {
            throw new IOException("Cannot initialize payload decryption", e);
        }
    }

    private static final class RecordCipher {
        private final SecretKeySpec key;
        private final byte[] nonce;
        private final Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        private long sequence;

        RecordCipher(byte[] ikm, byte[] salt) throws GeneralSecurityException {
            if (ikm.length != 16) throw new GeneralSecurityException("Invalid record key");
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(salt, "HmacSHA256"));
            byte[] prk = mac.doFinal(ikm);
            mac.init(new SecretKeySpec(prk, "HmacSHA256"));
            key = new SecretKeySpec(expand(mac, "Content-Encoding: aes128gcm", 16), "AES");
            nonce = expand(mac, "Content-Encoding: nonce", 12);
        }

        private static byte[] expand(Mac mac, String label, int length) {
            mac.update(label.getBytes(StandardCharsets.US_ASCII));
            mac.update((byte) 0);
            mac.update((byte) 1);
            return Arrays.copyOf(mac.doFinal(), length);
        }

        byte[] apply(int mode, byte[] bytes, int length) throws GeneralSecurityException {
            byte[] iv = nonce.clone();
            long counter = sequence++;
            for (int i = iv.length - 1; counter != 0; i--, counter >>>= 8) {
                iv[i] ^= (byte) counter;
            }
            cipher.init(mode, key, new GCMParameterSpec(128, iv));
            return cipher.doFinal(bytes, 0, length);
        }
    }

    private static final class RecordsInputStream extends InputStream {
        private final PushbackInputStream input;
        private final RecordCipher cipher;
        private final int size;
        private final long limit;
        private byte[] record = new byte[0];
        private long total;
        private long encodedTotal;
        private int offset;
        private int end;
        private boolean finished;

        RecordsInputStream(InputStream input, RecordCipher cipher, int size, long limit) {
            this.input = new PushbackInputStream(input);
            this.cipher = cipher;
            this.size = size;
            this.limit = limit;
        }

        @Override public int read() throws IOException {
            return next() ? Byte.toUnsignedInt(record[offset++]) : -1;
        }

        @Override public int read(byte[] bytes, int start, int length) throws IOException {
            Objects.checkFromIndexSize(start, length, bytes.length);
            if (length == 0) return 0;
            if (!next()) return -1;
            int count = Math.min(length, end - offset);
            System.arraycopy(record, offset, bytes, start, count);
            offset += count;
            return count;
        }

        private boolean next() throws IOException {
            while (offset == end && !finished) {
                byte[] encoded = input.readNBytes(size);
                if (encoded.length <= TAG_BYTES) throw new EOFException("Missing final encrypted record");
                encodedTotal += encoded.length;
                if (encodedTotal > limit + limit / 16 + 1_048_576) throw new SizeLimit();
                int following = input.read();
                finished = following == -1;
                if (!finished) input.unread(following);
                try {
                    record = cipher.apply(Cipher.DECRYPT_MODE, encoded, encoded.length);
                } catch (GeneralSecurityException e) {
                    throw new IOException("Invalid encrypted record", e);
                }
                end = record.length - 1;
                while (end >= 0 && record[end] == 0) end--;
                if (end < 0 || record[end] != (finished ? 2 : 1)) throw new IOException("Invalid record delimiter");
                total += end;
                if (total > limit) throw new SizeLimit();
                offset = 0;
            }
            return offset < end;
        }

        @Override public void close() throws IOException {
            input.close();
        }
    }
}
