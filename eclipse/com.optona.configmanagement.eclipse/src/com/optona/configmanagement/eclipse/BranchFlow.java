package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.BranchInfo;
import com.optona.configmanagement.core.ConfigException;
import com.optona.configmanagement.core.ConfigResolver;
import com.optona.configmanagement.core.GitClient;
import com.optona.configmanagement.core.RepoLayout;
import com.optona.configmanagement.core.SettingsDiff;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.window.Window;
import org.eclipse.swt.widgets.Shell;

/** Fetch, branch selection, dirty working copy question, checkout, fast-forward pull, rescan, diff dialog. */
final class BranchFlow {
    private BranchFlow() {
    }

    private static final class Scan {
        List<BranchInfo> branches = List.of();
        boolean dirty;
        boolean isRepo;
        String fetchWarning;
    }

    private static final class Switch {
        String from;
        List<SettingsDiff.Row> rows = List.of();
        boolean pulled;
        String pullWarning;
    }

    static void run(Shell shell, ConfigService service, Notifier notifier) {
        Async.run("Refreshing config repository…", shell.getDisplay(), monitor -> {
            RepoState st = service.settings();
            Scan scan = new Scan();
            Path root = service.rootPath();
            if (st.useGit && !Files.exists(root.resolve(".git"))) {
                if (st.repoUrl.isBlank()) throw new ConfigException("Repository URL is not set.");
                monitor.subTask("Cloning repository…");
                GitClient.Companion.clone(st.repoUrl.trim(), Paths.get(st.cloneDir.trim()));
            }
            GitClient git = service.git();
            scan.isRepo = git.isRepo();
            if (!scan.isRepo) return scan;
            monitor.subTask("git fetch --prune");
            try {
                git.fetchPrune();
            } catch (Exception e) {
                scan.fetchWarning = Errors.text(e);
            }
            scan.dirty = git.isDirty();
            scan.branches = git.branches();
            return scan;
        }, (scan, error) -> {
            SettingsStore.fireChanged();
            if (shell.isDisposed()) return;
            if (error != null) {
                MessageDialog.openError(shell, Plugin.TITLE, Errors.text(error));
                return;
            }
            if (!scan.isRepo) {
                notifier.info("The root folder is not a git repository; only the environment list was refreshed.");
                return;
            }
            if (scan.fetchWarning != null) {
                notifier.warn("Fetch failed; showing local branch information.\n" + scan.fetchWarning);
            }
            BranchPickerDialog dialog = new BranchPickerDialog(shell, scan.branches);
            if (dialog.open() != Window.OK) return;
            BranchInfo target = dialog.selected();
            if (target == null) return;
            boolean stash = false;
            if (scan.dirty && !target.getCurrent()) {
                int answer = new MessageDialog(
                        shell, "Working Copy Is Dirty", null,
                        "The working copy of the config repository has uncommitted changes.\nSwitch to branch '"
                                + target.getName() + "'?",
                        MessageDialog.WARNING, 2, "Stash", "Continue Anyway", "Cancel").open();
                if (answer == 0) stash = true;
                else if (answer != 1) return;
            }
            checkout(shell, service, notifier, target.getName(), stash);
        });
    }

    private static void checkout(Shell shell, ConfigService service, Notifier notifier, String branch, boolean stash) {
        RepoState st = service.settings();
        Async.run("Switching branch: " + branch, shell.getDisplay(), monitor -> {
            Switch sw = new Switch();
            GitClient git = service.git();
            RepoLayout layout = service.layout();
            String instance = st.lastInstance.isBlank() ? null : st.lastInstance;
            sw.from = git.currentBranch();
            Map<String, String> before = st.lastEnv.isBlank()
                    ? Map.of() : ConfigResolver.INSTANCE.repoSettings(layout, st.lastEnv, instance);
            if (!branch.equals(sw.from)) {
                if (stash) git.stash();
                git.checkout(branch);
            }
            // Selecting the current branch only pulls; a fast-forward that is not possible is reported, not forced.
            try {
                sw.pulled = git.fastForward();
            } catch (Exception e) {
                sw.pullWarning = Errors.text(e);
            }
            Map<String, String> after = st.lastEnv.isBlank()
                    ? Map.of() : ConfigResolver.INSTANCE.repoSettings(layout, st.lastEnv, instance);
            sw.rows = SettingsDiff.INSTANCE.diff(before, after);
            return sw;
        }, (sw, error) -> {
            SettingsStore.fireChanged();
            if (shell.isDisposed()) return;
            if (error != null) {
                MessageDialog.openError(shell, "Could Not Switch Branch", Errors.text(error));
                return;
            }
            // The secret cache is deliberately not reset: secrets belong to the environment, not to the branch.
            if (sw.pullWarning != null) {
                notifier.warn("Could not pull '" + branch + "' (fast-forward only); the local copy is used as is.\n"
                        + sw.pullWarning);
            }
            String what;
            if (!branch.equals(sw.from)) what = sw.from + " → " + branch + (sw.pulled ? " (pulled)" : "");
            else if (sw.pulled) what = branch + ": pulled new commits";
            else what = branch + ": already up to date";
            if (sw.rows.isEmpty()) {
                notifier.info(what + "; no setting differences in the selected environment. "
                        + "Use \"Resolve and Write\" to update the target.");
            } else {
                new SettingsDiffDialog(
                        shell, what + "      environment: " + st.lastEnv + " / " + st.lastInstance, sw.rows).open();
                notifier.info(sw.rows.size() + " settings changed. Use \"Resolve and Write\" to update the target.");
            }
        });
    }
}
