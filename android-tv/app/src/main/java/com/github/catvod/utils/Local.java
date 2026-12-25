package com.github.catvod.utils;

import android.content.Context;
import android.content.SharedPreferences;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.util.Arrays;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

import androidx.annotation.Keep;

import com.github.catvod.Runtime;

@Keep
public final class Local {

    private final String name;

    public Local(String siteKey) {
        if (siteKey == null || siteKey.isEmpty()) throw new IllegalArgumentException("Local requires a site key");
        name = "spider_local_" + Crypto.sha256(siteKey);
    }

    public String get(String key) {
        key = key(key);
        synchronized (Local.class) {
            String stored = secure().getString(Crypto.sha256(key), null);
            if (stored != null) return decrypt(key, stored);
            String old = legacy().getString(key, null);
            if (old == null) return null;
            set(key, old); // Remove plaintext only after the encrypted write commits.
            return old;
        }
    }

    public void set(String key, String value) {
        key = key(key);
        Json.strict(value);
        synchronized (Local.class) {
            try {
                Cipher cipher = cipher();
                cipher.init(Cipher.ENCRYPT_MODE, secretKey(true));
                cipher.updateAAD(aad(key));
                byte[] iv = cipher.getIV();
                byte[] sealed = cipher.doFinal(value.getBytes(StandardCharsets.UTF_8));
                byte[] stored = Arrays.copyOf(iv, iv.length + sealed.length);
                System.arraycopy(sealed, 0, stored, iv.length, sealed.length);
                if (!secure().edit().putString(Crypto.sha256(key), Base64.encodeToString(stored, Base64.NO_WRAP)).commit())
                    throw new IllegalStateException("Spider storage write failed");
                legacy().edit().remove(key).commit();
            } catch (GeneralSecurityException | java.io.IOException failure) {
                throw new IllegalStateException("Spider key storage unavailable");
            }
        }
    }

    public void delete(String key) {
        key = key(key);
        synchronized (Local.class) {
            // Clearing the legacy entry first prevents a stale value being migrated back.
            if (!legacy().edit().remove(key).commit() ||
                    !secure().edit().remove(Crypto.sha256(key)).commit())
                throw new IllegalStateException("Spider storage removal failed");
        }
    }

    public void clear() {
        synchronized (Local.class) {
            if (!legacy().edit().clear().commit() || !secure().edit().clear().commit())
                throw new IllegalStateException("Spider storage removal failed");
        }
    }

    private SharedPreferences legacy() {
        return Runtime.context().getSharedPreferences(name, Context.MODE_PRIVATE);
    }

    private SharedPreferences secure() {
        return Runtime.context().getSharedPreferences(name + "_encrypted", Context.MODE_PRIVATE);
    }

    private byte[] aad(String key) {
        return (name + ":" + key).getBytes(StandardCharsets.UTF_8);
    }

    private Cipher cipher() throws GeneralSecurityException {
        return Cipher.getInstance("AES/GCM/NoPadding");
    }

    private SecretKey secretKey(boolean create) throws GeneralSecurityException, java.io.IOException {
        String alias = "herrin-spider-local-v1";
        KeyStore store = KeyStore.getInstance("AndroidKeyStore");
        store.load(null);
        if (store.getKey(alias, null) instanceof SecretKey existing) return existing;
        if (!create) throw new GeneralSecurityException("Missing Spider key");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
        generator.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256).build());
        return generator.generateKey();
    }

    private String decrypt(String key, String encoded) {
        try {
            byte[] stored = Base64.decode(encoded, Base64.NO_WRAP);
            if (stored.length < 28) return null;
            Cipher cipher = cipher();
            cipher.init(Cipher.DECRYPT_MODE, secretKey(false), new GCMParameterSpec(128, stored, 0, 12));
            cipher.updateAAD(aad(key));
            return new String(cipher.doFinal(stored, 12, stored.length - 12), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | java.io.IOException | IllegalArgumentException unreadable) {
            return null;
        }
    }

    private String key(String key) {
        if (key == null || key.isEmpty()) throw new IllegalArgumentException("Local requires a nonempty key");
        return key;
    }
}
