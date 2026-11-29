package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.ConfigException;
import com.optona.configmanagement.core.ConfigResolver;
import com.optona.configmanagement.core.ConfigWriter;
import com.optona.configmanagement.core.GitClient;
import com.optona.configmanagement.core.ManualJsonProvider;
import com.optona.configmanagement.core.OverrideEntry;
import com.optona.configmanagement.core.Overrides;
import com.optona.configmanagement.core.PamHttpProvider;
import com.optona.configmanagement.core.RepoLayout;
import com.optona.configmanagement.core.Resolution;
import com.optona.configmanagement.core.ResolveRequest;
import com.optona.configmanagement.core.SecretCache;
import com.optona.configmanagement.core.WriteReport;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Orchestrator: turns the settings into the input of the core library. The core logic does not live here.
 * This class has no Eclipse dependency, so it can be exercised from a plain JVM (see {@link SmokeCheck}).
 * Every method that resolves, fetches, runs git or touches files must be called off the UI thread.
 */
public final class ConfigService {

    static final String SETTINGS_PATH = "Preferences | MyDebug Config Management | Repository and Target.";

    /** Where the current settings come from (preferences + secure storage in Eclipse, fixed values in tests). */
    public interface SettingsSource {
        RepoState repo();

        /** Complete PAM settings, including the secret fields. */
        PamState pam();

        /** The JSON entered by hand; empty if none. */
        String manualJson();
    }

    private final SettingsSource source;
    /** Secrets belong to the environment, not to the branch: one cache, and it is not reset when the branch changes. */
    private final SecretCache cache = new SecretCache();

    public ConfigService(SettingsSource source) {
        this.source = source;
    }

    public RepoState settings() {
        return source.repo();
    }

    public Path rootPath() throws ConfigException {
        String r = settings().effectiveRoot().trim();
        if (r.isEmpty()) throw new ConfigException("Root folder is not set. " + SETTINGS_PATH);
        return Paths.get(r);
    }

    public RepoLayout layout() throws ConfigException {
        RepoState s = settings();
        String common = s.commonDir.trim();
        return new RepoLayout(rootPath(), csvSet(s.excluded), common.isEmpty() ? "common" : common);
    }

    public Path targetDir() throws ConfigException {
        RepoState s = settings();
        if (s.appDir.isBlank()) throw new ConfigException("Target (application folder) is not set. " + SETTINGS_PATH);
        Path base = Paths.get(s.appDir.trim());
        return s.subPath.isBlank() ? base : base.resolve(s.subPath.trim());
    }

    public GitClient git() throws ConfigException {
        return new GitClient(rootPath());
    }

    /** Null if the root folder is not a git repository (or git cannot be run). */
    public String currentBranch() {
        try {
            GitClient git = git();
            return git.isRepo() ? git.currentBranch() : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** The -D argument that points the application at the application folder; null if it is not configured. */
    public String jvmArgument() {
        RepoState s = settings();
        if (s.jvmProperty.isBlank() || s.appDir.isBlank()) return null;
        return "-D" + s.jvmProperty.trim() + "=" + s.appDir.trim();
    }

    /** The key -> value map from the manual JSON or from the vault (cached). Throws PamException. */
    public Map<String, String> fetchSecrets(boolean refresh) {
        PamState s = source.pam();
        if (s.manual) return new ManualJsonProvider(source.manualJson(), s.dataField).fetch();
        PamHttpProvider provider = new PamHttpProvider(s.toPamSettings());
        return cache.get(s.url + "\u0000" + s.dataField, s.cacheMinutes, refresh, provider::fetch);
    }

    /** Builds the request for the core from the settings. Reads the overrides file; adds its problems to warnings. */
    public ResolveRequest request(String env, String instance, boolean usePam, List<String> warnings) throws Exception {
        RepoState s = settings();
        Map<String, String> local = Map.of();
        if (!s.overridesFile.isBlank()) {
            Path f = Paths.get(s.overridesFile.trim());
            if (Files.isRegularFile(f)) {
                local = Overrides.INSTANCE.parseProperties(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
            } else {
                warnings.add("Overrides file not found: " + f);
            }
        }
        List<OverrideEntry> table = new ArrayList<>();
        for (RepoState.OverrideBean o : s.overrides) {
            if (o.key.isBlank()) continue;
            String file = o.file.trim();
            table.add(new OverrideEntry(o.key.trim(), o.value, file.isEmpty() ? null : file));
        }
        return new ResolveRequest(
                layout(), env, instance, targetDir(), new ArrayList<>(s.protectedPatterns), table, local,
                s.addIfMissing, usePam, source.pam().manual ? "the manual values" : "the vault");
    }

    /** Collects, resolves and applies the overrides. Writes nothing. */
    public Resolution resolve(String env, String instance, boolean usePam, boolean refresh) throws Exception {
        List<String> extraWarnings = new ArrayList<>();
        ResolveRequest req = request(env, instance, usePam, extraWarnings);
        Resolution res = ConfigResolver.INSTANCE.resolve(req, () -> fetchSecrets(refresh));
        res.getWarnings().addAll(0, extraWarnings);
        return res;
    }

    public WriteReport write(Resolution res, boolean backup) throws Exception {
        return ConfigWriter.INSTANCE.write(res, backup, LocalDateTime.now());
    }

    static List<String> csv(String s) {
        List<String> out = new ArrayList<>();
        for (String part : s.split(",")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    static Set<String> csvSet(String s) {
        return new LinkedHashSet<>(csv(s));
    }
}
