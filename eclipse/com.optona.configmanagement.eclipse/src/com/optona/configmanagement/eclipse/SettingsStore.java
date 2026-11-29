package com.optona.configmanagement.eclipse;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.eclipse.core.runtime.preferences.IEclipsePreferences;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.osgi.service.prefs.BackingStoreException;

/**
 * Workspace-level (instance scope) settings. Only non-secret values are stored here; the secret ones are in
 * {@link SecretStore}.
 */
final class SettingsStore {
    private static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile ConfigService service;

    private SettingsStore() {
    }

    private static IEclipsePreferences node() {
        return InstanceScope.INSTANCE.getNode(Plugin.ID);
    }

    /** The service that reads the live settings. */
    static ConfigService service() {
        ConfigService s = service;
        if (s == null) {
            s = new ConfigService(new ConfigService.SettingsSource() {
                @Override
                public RepoState repo() {
                    return SettingsStore.repo();
                }

                @Override
                public PamState pam() {
                    return pamFull();
                }

                @Override
                public String manualJson() {
                    return SecretStore.loadQuietly().manualJson;
                }
            });
            service = s;
        }
        return s;
    }

    /** PAM settings without the secret fields (URL and truststore password are empty). Safe on the UI thread. */
    static PamState pamPlain() {
        IEclipsePreferences n = node();
        PamState d = new PamState();
        PamState s = new PamState();
        s.manual = n.getBoolean("pam.manual", d.manual);
        s.dataField = n.get("pam.dataField", d.dataField);
        s.connectTimeoutMs = n.getInt("pam.connectTimeoutMs", d.connectTimeoutMs);
        s.readTimeoutMs = n.getInt("pam.readTimeoutMs", d.readTimeoutMs);
        s.truststore = n.get("pam.truststore", d.truststore);
        s.cacheMinutes = n.getInt("pam.cacheMinutes", d.cacheMinutes);
        return s;
    }

    /** PAM settings including the secret fields. Reads secure storage: do NOT call on the UI thread. */
    static PamState pamFull() {
        PamState s = pamPlain();
        SecretStore.Secrets secrets = SecretStore.loadQuietly();
        s.url = secrets.pamUrl;
        s.truststorePassword = secrets.truststorePassword;
        return s;
    }

    /** Stores the non-secret PAM fields. */
    static void savePam(PamState s) {
        IEclipsePreferences n = node();
        n.putBoolean("pam.manual", s.manual);
        n.put("pam.dataField", s.dataField);
        n.putInt("pam.connectTimeoutMs", s.connectTimeoutMs);
        n.putInt("pam.readTimeoutMs", s.readTimeoutMs);
        n.put("pam.truststore", s.truststore);
        n.putInt("pam.cacheMinutes", s.cacheMinutes);
        flush(n);
    }

    static RepoState repo() {
        IEclipsePreferences n = node();
        RepoState d = new RepoState();
        RepoState s = new RepoState();
        s.useGit = n.getBoolean("repo.useGit", d.useGit);
        s.rootDir = n.get("repo.rootDir", d.rootDir);
        s.repoUrl = n.get("repo.repoUrl", d.repoUrl);
        s.cloneDir = n.get("repo.cloneDir", d.cloneDir);
        s.excluded = n.get("repo.excluded", d.excluded);
        s.commonDir = n.get("repo.commonDir", d.commonDir);
        s.appDir = n.get("repo.appDir", d.appDir);
        s.subPath = n.get("repo.subPath", d.subPath);
        s.jvmProperty = n.get("repo.jvmProperty", d.jvmProperty);
        s.protectedPatterns = parseStrings(n.get("repo.protectedPatterns", "[]"));
        s.overrides = parseOverrides(n.get("repo.overrides", "[]"));
        s.overridesFile = n.get("repo.overridesFile", d.overridesFile);
        s.addIfMissing = n.getBoolean("repo.addIfMissing", d.addIfMissing);
        s.backup = n.getBoolean("repo.backup", d.backup);
        s.lastEnv = n.get("repo.lastEnv", d.lastEnv);
        s.lastInstance = n.get("repo.lastInstance", d.lastInstance);
        return s;
    }

    static void saveRepo(RepoState s) {
        IEclipsePreferences n = node();
        n.putBoolean("repo.useGit", s.useGit);
        n.put("repo.rootDir", s.rootDir);
        n.put("repo.repoUrl", s.repoUrl);
        n.put("repo.cloneDir", s.cloneDir);
        n.put("repo.excluded", s.excluded);
        n.put("repo.commonDir", s.commonDir);
        n.put("repo.appDir", s.appDir);
        n.put("repo.subPath", s.subPath);
        n.put("repo.jvmProperty", s.jvmProperty);
        JsonArray patterns = new JsonArray();
        s.protectedPatterns.forEach(patterns::add);
        n.put("repo.protectedPatterns", patterns.toString());
        JsonArray overrides = new JsonArray();
        for (RepoState.OverrideBean o : s.overrides) {
            JsonObject obj = new JsonObject();
            obj.addProperty("key", o.key);
            obj.addProperty("value", o.value);
            obj.addProperty("file", o.file);
            overrides.add(obj);
        }
        n.put("repo.overrides", overrides.toString());
        n.put("repo.overridesFile", s.overridesFile);
        n.putBoolean("repo.addIfMissing", s.addIfMissing);
        n.putBoolean("repo.backup", s.backup);
        n.put("repo.lastEnv", s.lastEnv);
        n.put("repo.lastInstance", s.lastInstance);
        flush(n);
    }

    /** Remembers the environment / instance picked in the view. */
    static void rememberSelection(String env, String instance) {
        IEclipsePreferences n = node();
        n.put("repo.lastEnv", env == null ? "" : env);
        n.put("repo.lastInstance", instance == null ? "" : instance);
        flush(n);
    }

    static void addListener(Runnable r) {
        LISTENERS.add(r);
    }

    static void removeListener(Runnable r) {
        LISTENERS.remove(r);
    }

    /** Called when the settings or the branch change, so the view rescans the repository. */
    static void fireChanged() {
        for (Runnable r : LISTENERS) r.run();
    }

    private static void flush(IEclipsePreferences n) {
        try {
            n.flush();
        } catch (BackingStoreException e) {
            Plugin.log("Could not save the preferences.", e);
        }
    }

    private static List<String> parseStrings(String json) {
        List<String> out = new ArrayList<>();
        try {
            for (JsonElement e : JsonParser.parseString(json).getAsJsonArray()) out.add(e.getAsString());
        } catch (RuntimeException e) {
            // A damaged preference value is treated as empty.
        }
        return out;
    }

    private static List<RepoState.OverrideBean> parseOverrides(String json) {
        List<RepoState.OverrideBean> out = new ArrayList<>();
        try {
            for (JsonElement e : JsonParser.parseString(json).getAsJsonArray()) {
                JsonObject o = e.getAsJsonObject();
                out.add(new RepoState.OverrideBean(text(o, "key"), text(o, "value"), text(o, "file")));
            }
        } catch (RuntimeException e) {
            // A damaged preference value is treated as empty.
        }
        return out;
    }

    private static String text(JsonObject o, String name) {
        JsonElement e = o.get(name);
        return e == null || e.isJsonNull() ? "" : e.getAsString();
    }
}
