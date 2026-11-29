
package com.filesphere.service;

import com.filesphere.exception.StorageException;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.time.Duration;

@Service
public class S3Service {

    // Retained "CVLT1" marker intentionally for encrypted-file format compatibility.
    private static final byte[] MAGIC = "CVLT1".getBytes(
            java.nio.charset.StandardCharsets.US_ASCII);

    private static final int NONCE_LENGTH = 12;
    private static final int TAG_LENGTH_BITS = 128;

    private final Path storageRoot =
            Paths.get("filesphere-storage").toAbsolutePath().normalize();

    private final SecureRandom secureRandom = new SecureRandom();

    public S3Service() {
        try {
            Files.createDirectories(storageRoot);
        } catch (IOException e) {
            throw new StorageException(
                    "Could not create local storage folder.", e);
        }
    }

    private Path resolveKey(String key) {
        Path path = storageRoot.resolve(key).normalize();

        if (!path.startsWith(storageRoot)) {
            throw new StorageException(
                    "Invalid storage path.",
                    new IllegalArgumentException(
                            "Storage path is outside the allowed folder."));
        }

        return path;
    }

    private SecretKeySpec getEncryptionKey() {
        String encodedKey = System.getenv("FILESPHERE_ENCRYPTION_KEY");

        if (encodedKey == null || encodedKey.trim().isEmpty()) {
            throw new StorageException(
                    "FILESPHERE_ENCRYPTION_KEY is not configured.",
                    new IllegalStateException("Encryption key is missing."));
        }

        try {
            byte[] key = Base64.getDecoder().decode(encodedKey);

            if (key.length != 32) {
                throw new IllegalArgumentException(
                        "Encryption key must be 32 bytes.");
            }

            return new SecretKeySpec(key, "AES");
        } catch (IllegalArgumentException e) {
            throw new StorageException(
                    "Encryption key must be valid Base64 encoding of 32 bytes.", e);
        }
    }

    private byte[] encrypt(byte[] original) {
        try {
            byte[] nonce = new byte[NONCE_LENGTH];
            secureRandom.nextBytes(nonce);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    getEncryptionKey(),
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));

            byte[] encrypted = cipher.doFinal(original);

            byte[] stored = new byte[
                    MAGIC.length + nonce.length + encrypted.length];

            System.arraycopy(MAGIC, 0, stored, 0, MAGIC.length);
            System.arraycopy(
                    nonce, 0, stored, MAGIC.length, nonce.length);
            System.arraycopy(
                    encrypted, 0, stored,
                    MAGIC.length + nonce.length, encrypted.length);

            return stored;

        } catch (Exception e) {
            throw new StorageException("Could not encrypt file.", e);
        }
    }

    private byte[] decrypt(byte[] stored) {
        try {
            int minimumLength = MAGIC.length + NONCE_LENGTH + 16;

            if (stored.length < minimumLength
                    || !Arrays.equals(
                            MAGIC, Arrays.copyOfRange(
                                    stored, 0, MAGIC.length))) {
                throw new IllegalArgumentException(
                        "File is not in FileSphere encrypted format.");
            }

            byte[] nonce = Arrays.copyOfRange(
                    stored, MAGIC.length, MAGIC.length + NONCE_LENGTH);

            byte[] encrypted = Arrays.copyOfRange(
                    stored, MAGIC.length + NONCE_LENGTH, stored.length);

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    getEncryptionKey(),
                    new GCMParameterSpec(TAG_LENGTH_BITS, nonce));

            return cipher.doFinal(encrypted);

        } catch (Exception e) {
            throw new StorageException(
                    "Could not decrypt file. Check the encryption key and stored data.", e);
        }
    }

    public String uploadObject(
            String key, byte[] content, String contentType) {
        try {
            Path path = resolveKey(key);

            if (path.getParent() != null) {
                Files.createDirectories(path.getParent());
            }

            byte[] encryptedContent = encrypt(content);
            Files.write(path, encryptedContent);

            return "local-" + UUID.randomUUID();

        } catch (IOException e) {
            throw new StorageException(
                    "Could not save the encrypted file locally.", e);
        }
    }

    public void deleteObject(String key) {
        try {
            Files.deleteIfExists(resolveKey(key));
        } catch (IOException e) {
            throw new StorageException(
                    "Could not delete the local file.", e);
        }
    }

    public InputStream getObjectStream(String key) {
        try {
            byte[] stored = Files.readAllBytes(resolveKey(key));
            byte[] original = decrypt(stored);

            return new ByteArrayInputStream(original);

        } catch (IOException e) {
            throw new StorageException(
                    "Could not read the stored file.", e);
        }
    }

    public String generatePresignedDownloadUrl(
            String key, Duration validFor, String downloadFilename) {
        throw new UnsupportedOperationException(
                "Presigned download links require AWS S3.");
    }
}
