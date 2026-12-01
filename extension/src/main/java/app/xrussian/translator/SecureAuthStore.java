package app.xrussian.translator;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.Base64;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Own Android credentials only. Neither browser cookies nor another app's tokens are read. */
public final class SecureAuthStore implements ChatGptProvider.Store {
    // Storage identifiers survive updates so the existing app-private session remains readable.
    private static final String PREFERENCES = "newx_chatgpt_auth_private_v1";
    private static final String ENTRY = "encrypted_session";
    private static final String KEY_ALIAS = "app.morphe.newx.translation.chatgpt.v1";
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Object STORE_LOCK = new Object();

    interface Backend {
        String read();
        boolean write(String encrypted);
    }

    interface KeySource {
        SecretKey get() throws Exception;
    }

    private final Backend backend;
    private final KeySource keys;

    public SecureAuthStore(Context context) {
        final java.io.File file = new java.io.File(context.getApplicationContext().getNoBackupFilesDir(), PREFERENCES + ".vault");
        backend = new Backend() {
            @Override public String read() {
                if (!file.exists()) return null;
                try {
                    if (file.length() > MAX_BYTES * 2L) throw new java.io.IOException("Vault exceeds bounds");
                    return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.US_ASCII);
                } catch (Exception failure) { throw new IllegalStateException("Vault unavailable", failure); }
            }
            @Override public boolean write(String encrypted) {
                java.io.File pending = new java.io.File(file.getParentFile(), file.getName() + ".pending");
                try {
                    java.nio.file.Files.write(pending.toPath(), encrypted.getBytes(StandardCharsets.US_ASCII));
                    try { java.nio.file.Files.move(pending.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE); }
                    catch (java.nio.file.AtomicMoveNotSupportedException unsupported) { java.nio.file.Files.move(pending.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING); }
                    return true;
                } catch (Exception failure) { return false; }
                finally { if (pending.exists()) pending.delete(); }
            }
        };
        keys = () -> {
            synchronized (STORE_LOCK) {
                KeyStore store = KeyStore.getInstance("AndroidKeyStore");
                store.load(null);
                if (store.containsAlias(KEY_ALIAS)) {
                    java.security.Key key = store.getKey(KEY_ALIAS, null);
                    if (!(key instanceof SecretKey)) throw new IllegalStateException("Invalid key");
                    return (SecretKey) key;
                }
                KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES,
                        "AndroidKeyStore");
                generator.init(new KeyGenParameterSpec.Builder(KEY_ALIAS,
                        KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256).setRandomizedEncryptionRequired(true).build());
                return generator.generateKey();
            }
        };
    }

    SecureAuthStore(Backend backend, KeySource keys) {
        this.backend = backend;
        this.keys = keys;
    }

    @Override public JSONObject load() throws TranslationException {
        synchronized (STORE_LOCK) {
            try {
                String encoded = backend.read();
                if (encoded == null) return null;
                if (encoded.length() > MAX_BYTES * 2) throw new IllegalArgumentException("Too large");
                byte[] envelope = Base64.getDecoder().decode(encoded);
                if (envelope.length < 30 || envelope.length > MAX_BYTES || envelope[0] != 1)
                    throw new IllegalArgumentException("Invalid envelope");
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.DECRYPT_MODE, keys.get(),
                        new GCMParameterSpec(128, Arrays.copyOfRange(envelope, 1, 13)));
                cipher.updateAAD(PREFERENCES.getBytes(StandardCharsets.UTF_8));
                byte[] plain = cipher.doFinal(envelope, 13, envelope.length - 13);
                try {
                    return new JSONObject(ChatGptProvider.strictUtf8(plain));
                } finally { Arrays.fill(plain, (byte) 0); }
            } catch (Exception error) {
                // No fallback to plaintext or silently replacing a damaged session.
                throw new TranslationException("Не удалось открыть защищённую сессию ChatGPT. "
                        + "Очистите данные входа и войдите заново.", "VAULT_INVALID", 0, 0);
            }
        }
    }

    @Override public void save(JSONObject value) throws TranslationException {
        synchronized (STORE_LOCK) {
            byte[] plain = value.toString().getBytes(StandardCharsets.UTF_8);
            try {
                if (plain.length > MAX_BYTES - 32) throw new IllegalArgumentException("Too large");
                Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
                cipher.init(Cipher.ENCRYPT_MODE, keys.get());
                cipher.updateAAD(PREFERENCES.getBytes(StandardCharsets.UTF_8));
                byte[] iv = cipher.getIV();
                if (iv == null || iv.length != 12) throw new IllegalStateException("Invalid IV");
                byte[] encrypted = cipher.doFinal(plain);
                byte[] envelope = new byte[13 + encrypted.length];
                envelope[0] = 1;
                System.arraycopy(iv, 0, envelope, 1, 12);
                System.arraycopy(encrypted, 0, envelope, 13, encrypted.length);
                if (!backend.write(Base64.getEncoder().encodeToString(envelope)))
                    throw new IllegalStateException("Commit failed");
            } catch (Exception error) {
                throw new TranslationException("Защищённое хранилище ChatGPT недоступно.",
                        "VAULT_UNAVAILABLE", 0, 0);
            } finally { Arrays.fill(plain, (byte) 0); }
        }
    }
}
