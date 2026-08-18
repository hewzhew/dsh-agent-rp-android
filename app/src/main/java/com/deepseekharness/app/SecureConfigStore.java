package com.deepseekharness.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Stores the model API key as AES-GCM ciphertext backed by Android Keystore. */
final class SecureConfigStore {

    private static final String KEY_ALIAS = "dsh_agent_rp_api_key_v1";
    private static final String PREFS = "secure_config";
    private static final String CIPHERTEXT = "api_key_ciphertext";
    private static final String IV = "api_key_iv";

    private final Context context;
    private final SharedPreferences preferences;

    SecureConfigStore(Context context) {
        this.context = context.getApplicationContext();
        this.preferences = this.context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        migrateLegacyValue();
    }

    /** Returns whether an encrypted API key is present. */
    boolean hasApiKey() {
        return preferences.contains(CIPHERTEXT) && preferences.contains(IV);
    }

    /** Decrypts the API key for immediate process launch use. */
    String getApiKey() {
        if (!hasApiKey()) return "";
        try {
            byte[] iv = Base64.decode(preferences.getString(IV, ""), Base64.NO_WRAP);
            byte[] ciphertext = Base64.decode(preferences.getString(CIPHERTEXT, ""), Base64.NO_WRAP);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), new GCMParameterSpec(128, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("无法读取 Android Keystore 中的 API Key", e);
        }
    }

    /** Encrypts and atomically replaces the stored API key. */
    void setApiKey(String value) {
        if (value == null || value.isEmpty()) {
            preferences.edit().remove(CIPHERTEXT).remove(IV).apply();
            return;
        }
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey());
            byte[] ciphertext = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
            preferences.edit()
                    .putString(IV, Base64.encodeToString(cipher.getIV(), Base64.NO_WRAP))
                    .putString(CIPHERTEXT, Base64.encodeToString(ciphertext, Base64.NO_WRAP))
                    .commit();
        } catch (Exception e) {
            throw new IllegalStateException("无法把 API Key 写入 Android Keystore", e);
        }
    }

    private SecretKey getOrCreateKey() throws Exception {
        KeyStore keyStore = KeyStore.getInstance("AndroidKeyStore");
        keyStore.load(null);
        java.security.Key existing = keyStore.getKey(KEY_ALIAS, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;

        KeyGenerator generator = KeyGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return generator.generateKey();
    }

    private void migrateLegacyValue() {
        SharedPreferences legacy = context.getSharedPreferences("deepseekharness", Context.MODE_PRIVATE);
        String value = legacy.getString("api_key", "");
        if (!hasApiKey() && value != null && !value.isEmpty()) setApiKey(value);
        if (legacy.contains("api_key")) legacy.edit().remove("api_key").apply();
    }
}
