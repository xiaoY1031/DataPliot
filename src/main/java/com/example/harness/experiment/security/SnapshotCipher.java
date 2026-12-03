package com.example.harness.experiment.security;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;

/** AES-256-GCM envelope. The caller retains and manages the key separately. */
public final class SnapshotCipher {
    private static final byte[] MAGIC = { 'D', 'P', 'G', '1' };
    private final byte[] key;
    public SnapshotCipher(byte[] key) {
        if (key == null || key.length != 32) throw new IllegalArgumentException("AES-256 requires a 32-byte key");
        this.key = key.clone();
    }
    public byte[] encrypt(byte[] plaintext, byte[] associatedData) throws GeneralSecurityException {
        byte[] nonce = new byte[12]; new SecureRandom().nextBytes(nonce);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(associatedData);
        byte[] encrypted = cipher.doFinal(plaintext);
        return ByteBuffer.allocate(MAGIC.length + nonce.length + encrypted.length).put(MAGIC).put(nonce).put(encrypted).array();
    }
    public byte[] decrypt(byte[] envelope, byte[] associatedData) throws GeneralSecurityException {
        if (envelope.length < 32 || !Arrays.equals(MAGIC, Arrays.copyOf(envelope, MAGIC.length))) throw new GeneralSecurityException("Invalid snapshot envelope");
        byte[] nonce = Arrays.copyOfRange(envelope, 4, 16);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(associatedData);
        return cipher.doFinal(envelope, 16, envelope.length - 16);
    }
}
