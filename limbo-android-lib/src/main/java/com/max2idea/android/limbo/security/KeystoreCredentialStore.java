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
        if (vmId == null || secretValue == null) {
            return false;
        }
        String safeVmId = PathSecurity.sanitizeVmId(vmId);
        try {
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            byte[] ciphertext = cipher.doFinal(secretValue.getBytes(StandardCharsets.UTF_8));
            String encoded = Base64.encodeToString(iv, Base64.NO_WRAP)
                    + ":"
                    + Base64.encodeToString(ciphertext, Base64.NO_WRAP);
            return prefs.edit().putString("ssh_" + safeVmId, encoded).commit();
        } catch (Exception e) {
            Log.e(TAG, "Failed to encrypt SSH credential for VM " + safeVmId + ": " + e.getClass().getSimpleName());
            return false;
        }
    }

    public String getSshCredential(String vmId) {
        if (vmId == null) {
            return null;
        }
        String safeVmId = PathSecurity.sanitizeVmId(vmId);
        String encoded = prefs.getString("ssh_" + safeVmId, null);
        if (encoded == null || !encoded.contains(":")) {
            return null;
        }
        try {
            String[] parts = encoded.split(":", 2);
            byte[] iv = Base64.decode(parts[0], Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(parts[1], Base64.NO_WRAP);
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] plaintext = cipher.doFinal(ciphertext);
            return new String(plaintext, StandardCharsets.UTF_8);
        } catch (Exception e) {
            Log.e(TAG, "Failed to decrypt SSH credential for VM " + safeVmId + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    public boolean deleteSshCredential(String vmId) {
        if (vmId == null) {
            return false;
        }
        String safeVmId = PathSecurity.sanitizeVmId(vmId);
        return prefs.edit().remove("ssh_" + safeVmId).commit();
    }
}
