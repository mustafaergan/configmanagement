package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.BranchInfo;
import com.optona.configmanagement.core.ConfigException;
import com.optona.configmanagement.core.ConfigResolver;
import com.optona.configmanagement.core.Discovery;
import com.optona.configmanagement.core.FileStatus;
import com.optona.configmanagement.core.GitClient;
import com.optona.configmanagement.core.RepoLayout;
import com.optona.configmanagement.core.Resolution;
import com.optona.configmanagement.core.ResolvedFile;
import com.optona.configmanagement.core.SettingRow;
import com.optona.configmanagement.core.SettingsDiff;
import com.optona.configmanagement.core.Source;
import com.optona.configmanagement.core.Summary;
import com.optona.configmanagement.core.WriteReport;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Smoke test of the non-UI glue: settings -> ResolveRequest -> resolve -> write, plus the branch part of the core.
 * It only works on a temporary copy of the given repository and prints key names and counts, never a value.
 *
 * <p>Plain JVM: {@code java -cp <bundle classes>;lib/* com.optona.configmanagement.eclipse.SmokeCheck <repo> <values.json>}.
 * Inside Eclipse it is run by the {@code selfcheck} application.
 */
public final class SmokeCheck {
    private final List<String> report = new ArrayList<>();
    private final RepoState repo = new RepoState();
    private final PamState pam = new PamState();
    private String manualJson = "";
    private final ConfigService service = new ConfigService(new ConfigService.SettingsSource() {
        @Override
        public RepoState repo() {
            return repo;
        }

        @Override
        public PamState pam() {
            return pam;
        }

        @Override
        public String manualJson() {
            return manualJson;
        }
    });

    private SmokeCheck() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            System.err.println("Usage: SmokeCheck <config repository> <values.json>");
            System.exit(2);
        }
        for (String line : runOnCopy(Paths.get(args[0]), Paths.get(args[1]))) System.out.println(line);
        System.out.println("SMOKE CHECK PASSED");
    }

    /** Copies the repository to a temporary folder, runs every check there and deletes the folder again. */
    public static List<String> runOnCopy(Path sourceRepo, Path valuesJson) throws Exception {
        try (Fixture fixture = new Fixture(sourceRepo, valuesJson)) {
            SmokeCheck check = new SmokeCheck();
            check.run(fixture.root, fixture.json, fixture.work.resolve("app"));
            return check.report;
        }
    }

    /** A temporary copy of a config repository plus the manual values; deleted on close. */
    static final class Fixture implements AutoCloseable {
        final Path work;
        final Path root;
        final String json;

        Fixture(Path sourceRepo, Path valuesJson) throws IOException {
            work = Files.createTempDirectory("mydebug-config-smoke");
            root = work.resolve("repo");
            copyTree(sourceRepo, root);
            json = new String(Files.readAllBytes(valuesJson), StandardCharsets.UTF_8);
        }

        /** A service on fixed settings: this copy as the root folder, the manual values as the source. */
        ConfigService service(RepoState repo) {
            repo.rootDir = root.toString();
            repo.appDir = work.resolve("app").toString();
            repo.subPath = "conf";
            PamState pam = new PamState();
            pam.manual = true;
            return new ConfigService(new ConfigService.SettingsSource() {
                @Override
                public RepoState repo() {
                    return repo;
                }

                @Override
                public PamState pam() {
                    return pam;
                }

                @Override
                public String manualJson() {
                    return json;
                }
            });
        }

        @Override
        public void close() {
            deleteTree(work);
        }
    }

    private void run(Path root, String json, Path appDir) throws Exception {
        repo.rootDir = root.toString();
        repo.appDir = appDir.toString();
        repo.subPath = "conf";
        pam.manual = true;
        manualJson = json;

        // Discovery through the settings.
        RepoLayout layout = service.layout();
        List<String> envs = Discovery.INSTANCE.environments(layout);
        check(!envs.isEmpty(), "no environments found");
        String env = null;
        String instance = null;
        for (String e : envs) {
            List<String> instances = Discovery.INSTANCE.instances(layout, e);
            if (!instances.isEmpty()) {
                env = e;
                instance = instances.get(0);
                break;
            }
        }
        check(env != null, "no environment with an instance");
        report.add("environments: " + envs.size() + ", using " + env + " / " + instance);

        // 1. Plain resolve with the manual values.
        Resolution first = service.resolve(env, instance, true, false);
        check(first.getPamError() == null, "manual values were rejected: " + first.getPamError());
        check(!first.getFiles().isEmpty(), "no files collected");
        check(first.getPlaceholderTotal() > 0, "the demo data has no placeholders");
        check(first.getPamUsed(), "values were not requested");
        check(!first.getResolvedKeys().isEmpty(), "no key was resolved");
        check(first.getTargetDir().equals(appDir.resolve("conf")), "target is not <application folder>/<sub-path>");
        report.add("resolve: " + first.getFiles().size() + " files, " + first.getPlaceholderTotal()
                + " placeholders, resolved keys " + first.getResolvedKeys() + ", missing keys " + first.getMissingKeys());

        // 2. Settings with an override row and a protected file.
        SettingRow plain = first.getSettings().stream()
                .filter(r -> r.getSource() == Source.REPO).findFirst().orElse(null);
        check(plain != null, "no REPO setting to override");
        String overrideValue = "smoke-override-ç";
        repo.overrides.add(new RepoState.OverrideBean(" " + plain.getKey() + " ", overrideValue, plain.getFile()));
        repo.overrides.add(new RepoState.OverrideBean("", "ignored-because-the-key-is-empty", ""));
        String protectedName = first.getFiles().stream().map(ResolvedFile::getName)
                .filter(n -> !n.equalsIgnoreCase(plain.getFile())).findFirst().orElse(null);
        if (protectedName != null) repo.protectedPatterns.add(protectedName);

        Resolution res = service.resolve(env, instance, true, false);
        SettingRow overridden = res.getSettings().stream()
                .filter(r -> r.getKey().equals(plain.getKey()) && r.getFile().equals(plain.getFile()))
                .findFirst().orElse(null);
        check(overridden != null && overridden.getSource() == Source.TABLE, "the override row was not applied");
        check(overrideValue.equals(overridden.getValue()), "the override value is wrong");
        check(res.getOverriddenKeys().contains(plain.getKey()), "the overridden key is not reported");
        if (protectedName != null) {
            ResolvedFile p = file(res, protectedName);
            check(p.getStatus() == FileStatus.PROTECTED && p.getOutput() == null, "the protected file was opened");
        }
        report.add("override: " + plain.getFile() + "/" + plain.getKey() + " -> source "
                + Labels.cell(overridden, 2, true, false) + ", protected file: " + protectedName);
        // Table cells: masking and the manual labels.
        check("••••••••".equals(Labels.cell(overridden, 3, true, false)),
                "an overridden value is not masked");
        check(overrideValue.equals(Labels.cell(overridden, 3, true, true)), "\"Show values\" does not show");
        SettingRow fromValues = res.getSettings().stream()
                .filter(r -> r.getSource() == Source.PAM).findFirst().orElse(null);
        check(fromValues != null, "no setting was filled from the values");
        check("MANUAL".equals(Labels.cell(fromValues, 2, true, true)), "manual source label");
        check("PAM".equals(Labels.cell(fromValues, 2, false, true)), "vault source label");

        // 3. Write and compare the bytes on disk.
        int toWrite = res.count(FileStatus.WRITE);
        WriteReport written = service.write(res, true);
        check(written.getWritten().size() == toWrite, "not every file was written");
        check(written.getBackups().isEmpty(), "a backup was made although the target was empty");
        for (ResolvedFile f : res.getFiles()) {
            if (f.getStatus() == FileStatus.PROTECTED) {
                check(!Files.exists(f.getTarget()), "a protected file was written: " + f.getName());
                continue;
            }
            byte[] onDisk = Files.readAllBytes(f.getTarget());
            check(Arrays.equals(onDisk, f.getOutput()), "bytes on disk differ: " + f.getName());
            String text = new String(onDisk, StandardCharsets.ISO_8859_1);
            for (String key : res.getResolvedKeys()) {
                check(!text.contains("{{" + key + "}}"), "placeholder left in " + f.getName() + ": " + key);
            }
            if (f.getPlaceholders() == 0 && !f.getName().equalsIgnoreCase(plain.getFile())) {
                check(Arrays.equals(onDisk, Files.readAllBytes(f.getSource())),
                        "an untouched file is not byte-identical: " + f.getName());
            }
        }
        check(new String(Files.readAllBytes(file(res, plain.getFile()).getTarget()), StandardCharsets.UTF_8)
                .contains(overrideValue), "the override is not in the written file (UTF-8)");
        report.add("write: " + written.getWritten().size() + " files written to <app>/conf, bytes verified");
        for (String line : Summary.INSTANCE.lines(res, written, "summary:", "branch", service.jvmArgument())) {
            report.add(line);
        }

        // 4. A second resolve finds nothing to do.
        Resolution again = service.resolve(env, instance, true, false);
        check(!again.getHasChanges(), "the second resolve still wants to write");
        report.add("second resolve: " + again.count(FileStatus.UNCHANGED) + " unchanged, nothing to write");

        // 5. A changed target file is written again, with a backup.
        ResolvedFile victim = again.getFiles().stream()
                .filter(f -> f.getStatus() == FileStatus.UNCHANGED).findFirst().orElseThrow();
        Files.write(victim.getTarget(), "changed-by-hand\r\n".getBytes(StandardCharsets.UTF_8));
        Resolution third = service.resolve(env, instance, true, false);
        check(third.count(FileStatus.WRITE) == 1, "exactly one file should need writing");
        WriteReport rewritten = service.write(third, true);
        check(rewritten.getBackups().size() == 1 && Files.exists(rewritten.getBackups().get(0)), "no backup");
        check(Arrays.equals(Files.readAllBytes(victim.getTarget()), victim.getOutput()), "the file was not restored");
        report.add("rewrite with backup: 1 file, backup " + rewritten.getBackups().get(0).getFileName());

        // 6. Without the values the placeholders stay and the rows are marked.
        Resolution noPam = service.resolve(env, instance, false, false);
        check(!noPam.getPamUsed() && noPam.getResolvedKeys().isEmpty(), "values were used although switched off");
        SettingRow unresolved = noPam.getSettings().stream()
                .filter(r -> r.getSource() == Source.PAM_MISSING).findFirst().orElse(null);
        check(unresolved != null, "no unresolved row without the values");
        check(Labels.cell(unresolved, 3, true, false).startsWith("UNRESOLVED  ({{"), "unresolved cell text");
        check("MANUAL ✗".equals(Labels.cell(unresolved, 2, true, false)), "unresolved manual label");
        report.add("without values: " + noPam.getMissingKeys().size() + " keys left as placeholders");

        // 7. Broken manual JSON is reported as an error, and the message does not repeat the input.
        String good = manualJson;
        manualJson = "{ \"SMOKE_SECRET_MARKER\": ";
        Resolution broken = service.resolve(env, instance, true, false);
        check(broken.getPamError() != null, "broken JSON was accepted");
        check(!broken.getPamError().contains("SMOKE_SECRET_MARKER"), "the error message repeats the input");
        report.add("broken manual JSON: \"" + broken.getPamError() + "\"");
        manualJson = good;

        // 8. The write target must not be inside the repository.
        String appBefore = repo.appDir;
        repo.appDir = root.resolve(env).toString();
        try {
            service.resolve(env, instance, true, false);
            throw new AssertionError("a target inside the repository was accepted");
        } catch (Exception e) {
            check(e instanceof ConfigException, "unexpected error for a target inside the repository: " + e);
            report.add("target inside repository: rejected (\"" + e.getMessage() + "\")");
        }
        repo.appDir = appBefore;

        // 9. Missing settings give the messages that point at the preference page.
        String rootBefore = repo.rootDir;
        repo.rootDir = " ";
        try {
            service.layout();
            throw new AssertionError("an empty root folder was accepted");
        } catch (ConfigException e) {
            check(e.getMessage().startsWith("Root folder is not set."), "root folder message");
        }
        repo.rootDir = rootBefore;

        branches(env, instance);
    }

    /** Branch part: list, settings before / after a checkout, fast-forward. Skipped if the copy is not a repository. */
    private void branches(String env, String instance) throws Exception {
        GitClient git = service.git();
        if (!git.isRepo()) {
            report.add("git: skipped (the copy is not a git repository)");
            return;
        }
        String current = service.currentBranch();
        check(current != null, "git could not be run");
        List<BranchInfo> branches = git.branches();
        check(branches.stream().anyMatch(b -> b.getCurrent() && b.getName().equals(current)), "current branch not listed");
        check("Pull".equals(Labels.okButton(branches.stream().filter(BranchInfo::getCurrent).findFirst().get())),
                "OK label for the current branch");
        BranchInfo other = branches.stream().filter(b -> !b.getCurrent()).findFirst().orElse(null);
        report.add("git: on " + current + ", " + branches.size() + " branches, dirty=" + git.isDirty());
        if (other == null) return;
        check("Switch".equals(Labels.okButton(other)), "OK label for another branch");
        RepoLayout layout = service.layout();
        Map<String, String> before = ConfigResolver.INSTANCE.repoSettings(layout, env, instance);
        git.checkout(other.getName());
        check(other.getName().equals(git.currentBranch()), "checkout did not switch");
        boolean pulled = git.fastForward();
        Map<String, String> after = ConfigResolver.INSTANCE.repoSettings(layout, env, instance);
        List<SettingsDiff.Row> rows = SettingsDiff.INSTANCE.diff(before, after);
        StringBuilder kinds = new StringBuilder();
        for (SettingsDiff.Row r : rows) kinds.append(' ').append(r.getKey()).append('=').append(r.getKind());
        report.add("git: " + current + " -> " + other.getName() + " (pulled=" + pulled + "), " + rows.size()
                + " setting differences:" + kinds);
    }

    private static ResolvedFile file(Resolution res, String name) {
        return res.getFiles().stream().filter(f -> f.getName().equals(name)).findFirst().orElseThrow();
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError("Smoke check failed: " + message);
    }

    private static void copyTree(Path from, Path to) throws IOException {
        try (Stream<Path> stream = Files.walk(from)) {
            for (Path p : (Iterable<Path>) stream::iterator) {
                Path target = to.resolve(from.relativize(p).toString());
                if (Files.isDirectory(p)) Files.createDirectories(target);
                else Files.copy(p, target);
            }
        }
    }

    private static void deleteTree(Path dir) {
        try (Stream<Path> stream = Files.walk(dir)) {
            for (Path p : (Iterable<Path>) stream.sorted(Comparator.reverseOrder())::iterator) {
                // Git marks its object files read-only; on Windows they cannot be deleted in that state.
                p.toFile().setWritable(true);
                Files.deleteIfExists(p);
            }
        } catch (IOException e) {
            System.err.println("Could not delete the temporary folder: " + dir);
        }
    }
}
