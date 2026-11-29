package com.optona.configmanagement.eclipse;

import java.io.IOException;
import org.eclipse.equinox.security.storage.ISecurePreferences;
import org.eclipse.equinox.security.storage.SecurePreferencesFactory;
import org.eclipse.equinox.security.storage.StorageException;

/**
 * The secret settings: the PAM URL (it carries the token), the truststore password and the manual JSON.
 * They live in Eclipse secure storage, encrypted, and never in plain preferences. Reading may ask for the master
 * password on some platforms, so {@link #load()} and {@link #save(Secrets)} must not be called on the UI thread.
 */
final class SecretStore {

    static final class Secrets {
        String pamUrl = "";
        String truststorePassword = "";
        String manualJson = "";

        Secrets copy() {
            Secrets c = new Secrets();
            c.pamUrl = pamUrl;
            c.truststorePassword = truststorePassword;
            c.manualJson = manualJson;
            return c;
        }
    }

    private static final String KEY_URL = "pamUrl";
    private static final String KEY_TRUSTSTORE_PASSWORD = "truststorePassword";
    private static final String KEY_MANUAL_JSON = "manualJson";

    private static volatile Secrets cached;

    private SecretStore() {
    }

    private static ISecurePreferences node() throws StorageException {
        ISecurePreferences root = SecurePreferencesFactory.getDefault();
        if (root == null) {
            throw new StorageException(StorageException.NO_SECURE_MODULE, "Secure storage is not available.");
        }
        return root.node(Plugin.ID);
    }

    /** Reads the secrets (cached after the first successful read). */
    static Secrets load() throws StorageException {
        Secrets c = cached;
        if (c != null) return c.copy();
        ISecurePreferences node = node();
        Secrets s = new Secrets();
        s.pamUrl = node.get(KEY_URL, "");
        s.truststorePassword = node.get(KEY_TRUSTSTORE_PASSWORD, "");
        s.manualJson = node.get(KEY_MANUAL_JSON, "");
        cached = s;
        return s.copy();
    }

    /** Like {@link #load()}, but a failure is logged (without any value) and empty secrets are returned. */
    static Secrets loadQuietly() {
        try {
            return load();
        } catch (StorageException e) {
            Plugin.log("Could not read secure storage (" + e.getClass().getSimpleName() + ").", null);
            return new Secrets();
        }
    }

    /** Makes new values effective in memory right away; {@link #save(Secrets)} persists them afterwards. */
    static void remember(Secrets s) {
        cached = s.copy();
    }

    /** Drops the in-memory copy, so the next {@link #load()} reads secure storage again (used by the self-check). */
    static void forget() {
        cached = null;
    }

    static void save(Secrets s) throws StorageException, IOException {
        ISecurePreferences node = node();
        put(node, KEY_URL, s.pamUrl);
        put(node, KEY_TRUSTSTORE_PASSWORD, s.truststorePassword);
        put(node, KEY_MANUAL_JSON, s.manualJson);
        node.flush();
        cached = s.copy();
    }

    private static void put(ISecurePreferences node, String key, String value) throws StorageException {
        if (value == null || value.isEmpty()) node.remove(key);
        else node.put(key, value, true);
    }
}
