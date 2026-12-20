/*
 * License: GPL-2.0 (see COPYING)
 */
package com.max2idea.android.limbo.security;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import android.util.Log;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Per-VM SSH credential store backed by AndroidKeyStore (AES-256-GCM).
 * Never logs plaintext secrets and never embeds hardcoded keys.
 */
public class KeystoreCredentialStore {
    private static final String TAG = "KeystoreCredStore";
    private static final String ANDROID_KEYSTORE = "AndroidKeyStore";
    private static final String KEY_ALIAS = "limbo_vm_ssh_master_key_v1";
    private static final String PREFS_NAME = "limbo_encrypted_creds";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_TAG_BITS = 128;
    private static final int GCM_IV_BYTES = 12;
    private static final int MAX_CREDENTIAL_BYTES = 64 * 1024;
    private static final String FORMAT_V2 = "v2";

    private final SharedPreferences prefs;

    public KeystoreCredentialStore(Context context) {
        this.prefs = context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance(ANDROID_KEYSTORE);
        keyStore.load(null);
        KeyStore.Entry entry = keyStore.getEntry(KEY_ALIAS, null);
        if (entry instanceof KeyStore.SecretKeyEntry) {
            return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
        }

        KeyGenerator keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE);
        KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build();
        keyGenerator.init(spec);
        return keyGenerator.generateKey();
    }

    public boolean saveSshCredential(String vmId, String secretValue) {
        if (vmId == null || secretValue == null || secretValue.isEmpty()) {
            return false;
        }
        byte[] plaintext = secretValue.getBytes(StandardCharsets.UTF_8);
        if (plaintext.length > MAX_CREDENTIAL_BYTES) {
            Arrays.fill(plaintext, (byte) 0);
            return false;
        }
        byte[] iv = null;
        byte[] ciphertext = null;
        String safeVmId = "unknown";
        try {
            safeVmId = PathSecurity.sanitizeVmId(vmId);
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            cipher.updateAAD(buildAad(safeVmId));
            iv = cipher.getIV();
            ciphertext = cipher.doFinal(plaintext);
            String encoded = FORMAT_V2
                    + ":"
                    + Base64.encodeToString(iv, Base64.NO_WRAP)
                    + ":"
                    + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
            return prefs.edit().putString("ssh_" + safeVmId, encoded).commit();
        } catch (Exception e) {
            Log.e(TAG, "Failed to encrypt SSH credential for VM " + safeVmId + ": " + e.getClass().getSimpleName());
            return false;
        } finally {
            Arrays.fill(plaintext, (byte) 0);
            if (iv != null) {
                Arrays.fill(iv, (byte) 0);
            }
            if (ciphertext != null) {
                Arrays.fill(ciphertext, (byte) 0);
            }
        }
    }

    public String getSshCredential(String vmId) {
        if (vmId == null) {
            return null;
        }
        String safeVmId = PathSecurity.sanitizeVmId(vmId);
        String encoded = prefs.getString("ssh_" + safeVmId, null);
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        try {
            String[] parts = encoded.split(":", -1);
            final boolean version2 = parts.length == 3 && FORMAT_V2.equals(parts[0]);
            if ((!version2 && parts.length != 2) || (version2 && parts.length != 3)) {
                return null;
            }
            int ivIndex = version2 ? 1 : 0;
            int ciphertextIndex = version2 ? 2 : 1;
            byte[] iv = Base64.decode(parts[ivIndex], Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(parts[ciphertextIndex], Base64.NO_WRAP);
            try {
                if (iv.length != GCM_IV_BYTES || ciphertext.length < GCM_TAG_BITS / 8
                        || ciphertext.length > MAX_CREDENTIAL_BYTES + GCM_TAG_BITS / 8) {
                    return null;
                }
                SecretKey key = getOrCreateKey();
                Cipher cipher = Cipher.getInstance(TRANSFORMATION);
                cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
                // Version 1 records remain readable for backward compatibility. New records
                // authenticate the VM identifier so ciphertext cannot be moved between VMs.
                if (version2) {
                    cipher.updateAAD(buildAad(safeVmId));
                }
                byte[] plaintext = cipher.doFinal(ciphertext);
                try {
                    return new String(plaintext, StandardCharsets.UTF_8);
                } finally {
                    Arrays.fill(plaintext, (byte) 0);
                }
            } finally {
                Arrays.fill(iv, (byte) 0);
                Arrays.fill(ciphertext, (byte) 0);
            }
        } catch (Exception e) {
            Log.e(TAG, "Failed to decrypt SSH credential for VM " + safeVmId + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    private static byte[] buildAad(String safeVmId) {
        return ("limbo:ssh:" + safeVmId).getBytes(StandardCharsets.UTF_8);
    }

    public boolean deleteSshCredential(String vmId) {
        if (vmId == null) {
            return false;
        }
        String safeVmId = PathSecurity.sanitizeVmId(vmId);
        return prefs.edit().remove("ssh_" + safeVmId).commit();
    }
}
