package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.Discovery;
import com.optona.configmanagement.core.Resolution;
import com.optona.configmanagement.core.SettingsDiff;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.eclipse.core.runtime.IConfigurationElement;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.core.runtime.preferences.InstanceScope;
import org.eclipse.equinox.app.IApplication;
import org.eclipse.equinox.app.IApplicationContext;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.osgi.framework.Bundle;
import org.osgi.framework.FrameworkUtil;

/**
 * Headless diagnostic, started with
 * {@code eclipsec -nosplash -application com.optona.configmanagement.eclipse.selfcheck [options]}:
 * proves that the bundle resolves, that the embedded core / kotlin-stdlib / gson classes load inside OSGi and that
 * the view, the preference pages and the commands are registered.
 * <ul>
 *   <li>{@code -repo <dir> -values <file.json>}: also runs {@link SmokeCheck} on a temporary copy of the repository;</li>
 *   <li>{@code -secure}: also writes, reads back and removes test entries in secure storage
 *       (combine with {@code -eclipse.keyring <file>} to keep the real storage untouched);</li>
 *   <li>{@code -ui}: also builds the view panel, the dialogs and the preference pages in a shell that is never
 *       shown, and prints the texts found in them (needs -repo and -values).</li>
 * </ul>
 * Prints names and counts only, never a value.
 */
public final class SelfCheckApplication implements IApplication {

    @Override
    public Object start(IApplicationContext context) {
        String[] args = (String[]) context.getArguments().get(IApplicationContext.APPLICATION_ARGS);
        Path repo = null;
        Path values = null;
        boolean ui = false;
        boolean secure = false;
        for (int i = 0; args != null && i < args.length; i++) {
            if ("-repo".equals(args[i]) && i + 1 < args.length) repo = Paths.get(args[++i]);
            else if ("-values".equals(args[i]) && i + 1 < args.length) values = Paths.get(args[++i]);
            else if ("-ui".equals(args[i])) ui = true;
            else if ("-secure".equals(args[i])) secure = true;
        }
        try {
            bundle();
            registry();
            if (secure) secureStorage();
            if (repo != null && values != null) {
                for (String line : SmokeCheck.runOnCopy(repo, values)) out("smoke: " + line);
                if (ui) ui(repo, values);
            }
            out("SELFCHECK PASSED");
            return IApplication.EXIT_OK;
        } catch (Throwable t) {
            out("SELFCHECK FAILED: " + t);
            t.printStackTrace(System.out);
            return Integer.valueOf(1);
        }
    }

    @Override
    public void stop() {
        // nothing to stop
    }

    private static void out(String line) {
        System.out.println("[selfcheck] " + line);
        System.out.flush();
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void bundle() throws Exception {
        Bundle b = FrameworkUtil.getBundle(SelfCheckApplication.class);
        out("bundle " + b.getSymbolicName() + " " + b.getVersion() + " state=" + state(b.getState()));
        out("Bundle-ClassPath: " + b.getHeaders().get("Bundle-ClassPath"));
        for (String name : new String[] {
            "com.optona.configmanagement.core.ConfigResolver", "kotlin.jvm.internal.Intrinsics",
            "com.google.gson.JsonParser"}) {
            Class<?> c = Class.forName(name);
            require(FrameworkUtil.getBundle(c) == b, name + " was not loaded from this bundle");
            out("loaded " + name + " from " + c.getProtectionDomain().getCodeSource().getLocation());
        }
        // A call that crosses Java -> Kotlin -> kotlin-stdlib and gson.
        Map<String, String> parsed =
                new com.optona.configmanagement.core.ManualJsonProvider("{\"A\":\"1\",\"B\":\"2\"}", "").fetch();
        require(parsed.size() == 2, "the core could not parse JSON");
        require(Discovery.INSTANCE != null, "Kotlin object not initialised");
        out("core call through kotlin-stdlib and gson: ok");
        for (String name : new String[] {
            "ConfigView", "ConfigPanel", "PamPreferencePage", "RepoPreferencePage", "PreviewDialog", "DiffViewer",
            "BranchPickerDialog", "SettingsDiffDialog", "BranchFlow", "RefreshBranchHandler", "TestPamHandler",
            "WorkspaceRefresh", "SecretStore", "SettingsStore"}) {
            Class.forName(Plugin.ID + "." + name);
        }
        out("UI and storage classes load (their Eclipse dependencies resolve)");
    }

    private static String state(int state) {
        switch (state) {
            case Bundle.ACTIVE:
                return "ACTIVE";
            case Bundle.STARTING:
                return "STARTING";
            case Bundle.RESOLVED:
                return "RESOLVED";
            case Bundle.INSTALLED:
                return "INSTALLED";
            default:
                return Integer.toString(state);
        }
    }

    private static void registry() {
        require(contributes("org.eclipse.ui.views", "view", Plugin.VIEW_ID), "the view is not registered");
        require(contributes("org.eclipse.ui.preferencePages", "page", Plugin.ID + ".preferences"),
                "the first preference page is not registered");
        require(contributes("org.eclipse.ui.preferencePages", "page", Plugin.ID + ".preferences.repo"),
                "the second preference page is not registered");
        require(contributes("org.eclipse.ui.commands", "command", Plugin.ID + ".refresh"), "command not registered");
        require(contributes("org.eclipse.ui.commands", "command", Plugin.ID + ".testPam"), "command not registered");
        out("extension registry: view, 2 preference pages and 2 commands are registered");
        RepoState repo = SettingsStore.repo();
        PamState pam = SettingsStore.pamPlain();
        require(".git, .idea".equals(new RepoState().excluded) && "common".equals(new RepoState().commonDir)
                && "app.dir".equals(new RepoState().jvmProperty), "defaults");
        out("instance preferences readable (root folder set: " + !repo.effectiveRoot().isBlank()
                + ", manual source: " + pam.manual + ")");
    }

    private static boolean contributes(String point, String element, String id) {
        for (IConfigurationElement e : Platform.getExtensionRegistry().getConfigurationElementsFor(point)) {
            if (element.equals(e.getName()) && id.equals(e.getAttribute("id"))
                    && Plugin.ID.equals(e.getContributor().getName())) {
                return true;
            }
        }
        return false;
    }

    /** Round trip through secure storage with marker values; the entries are removed again. */
    private static void secureStorage() throws Exception {
        SecretStore.Secrets before = SecretStore.load();
        require(before.pamUrl.isEmpty() && before.truststorePassword.isEmpty() && before.manualJson.isEmpty(),
                "secure storage already holds settings of this plug-in; not touching them");
        SecretStore.Secrets s = new SecretStore.Secrets();
        s.pamUrl = "https://vault.invalid/secret?token=SELFCHECK-TOKEN";
        s.truststorePassword = "SELFCHECK-PASSWORD";
        s.manualJson = "{\"SELFCHECK\":\"SELFCHECK-VALUE\"}";
        try {
            SecretStore.save(s);
            SecretStore.forget();
            SecretStore.Secrets back = SecretStore.load();
            require(s.pamUrl.equals(back.pamUrl) && s.truststorePassword.equals(back.truststorePassword)
                    && s.manualJson.equals(back.manualJson), "secure storage did not return what was stored");
            // The plain preferences of the bundle must not contain any of it.
            StringBuilder plain = new StringBuilder();
            for (String key : InstanceScope.INSTANCE.getNode(Plugin.ID).keys()) {
                plain.append(key).append('=').append(InstanceScope.INSTANCE.getNode(Plugin.ID).get(key, "")).append('\n');
            }
            require(!plain.toString().contains("SELFCHECK"), "a secret reached the plain preferences");
            out("secure storage: stored, read back and compared 3 entries; none of them is in the plain preferences");
        } finally {
            SecretStore.save(new SecretStore.Secrets());
            SecretStore.forget();
        }
        out("secure storage: test entries removed");
    }

    /** Builds every window without showing it and prints the texts found. */
    private static void ui(Path repoDir, Path values) throws Exception {
        Display display = new Display();
        try (SmokeCheck.Fixture fixture = new SmokeCheck.Fixture(repoDir, values)) {
            RepoState repo = new RepoState();
            ConfigService service = fixture.service(repo);
            List<String> envs = Discovery.INSTANCE.environments(service.layout());
            String env = envs.get(0);
            List<String> instances = Discovery.INSTANCE.instances(service.layout(), env);
            String instance = instances.isEmpty() ? null : instances.get(0);
            repo.lastEnv = env;
            repo.lastInstance = instance == null ? "" : instance;
            repo.protectedPatterns.add("*.xml");

            Shell shell = new Shell(display);
            shell.setLayout(new org.eclipse.swt.layout.FillLayout());
            ConfigPanel panel = new ConfigPanel(shell, service);
            settle(display);
            dump("view panel", shell);
            Combo envCombo = find(shell, Combo.class, 0);
            Combo instanceCombo = find(shell, Combo.class, 1);
            require(envCombo.getItemCount() == envs.size(), "the environment combo was not filled");
            require(instanceCombo.getItemCount() == instances.size(), "the instance combo was not filled");
            require(env.equals(envCombo.getText()), "the environment was not selected");

            Resolution res = service.resolve(env, instance, true, false);
            PreviewDialog preview = new PreviewDialog(shell, res, service.currentBranch(), true, true);
            created(preview, "preview dialog");
            Table previewTable = find(preview.getShell(), Table.class, 0);
            require(previewTable.getItemCount() == res.getFiles().size(), "the preview table is incomplete");
            preview.close();

            DiffViewer.Fallback diff = new DiffViewer.Fallback(shell, "example.properties",
                    "A=1\n".getBytes(StandardCharsets.UTF_8), "A=2\n".getBytes(StandardCharsets.UTF_8),
                    "Current in target", "To be written");
            created(diff, "fallback diff dialog");
            diff.close();

            if (service.git().isRepo()) {
                BranchPickerDialog picker = new BranchPickerDialog(shell, service.git().branches());
                created(picker, "branch picker");
                picker.close();
            }

            List<SettingsDiff.Row> rows = SettingsDiff.INSTANCE.diff(Map.of("a.properties/X", "1"),
                    Map.of("a.properties/X", "2", "a.properties/Y", "3"));
            SettingsDiffDialog diffDialog = new SettingsDiffDialog(shell, "main → other      environment: e / i", rows);
            created(diffDialog, "setting differences dialog");
            diffDialog.close();

            for (PreferencePage page : new PreferencePage[] {new PamPreferencePage(), new RepoPreferencePage()}) {
                Shell pageShell = new Shell(shell);
                pageShell.setLayout(new org.eclipse.swt.layout.FillLayout());
                page.createControl(pageShell);
                settle(display);
                dump(page.getClass().getSimpleName(), pageShell);
                pageShell.dispose();
            }
            require(panel.control() != null && !panel.control().isDisposed(), "the panel was disposed");
            shell.dispose();
            out("ui: every window was built without an error (nothing was shown on screen)");
        } finally {
            display.dispose();
        }
    }

    private static void created(Dialog dialog, String name) {
        dialog.create();
        settle(dialog.getShell().getDisplay());
        dump(name + " \"" + dialog.getShell().getText() + "\"", dialog.getShell());
    }

    /** Waits for the background jobs of this bundle and runs the UI updates they queued. */
    private static void settle(Display display) {
        try {
            for (int i = 0; i < 3; i++) {
                Job.getJobManager().join(Async.FAMILY, null);
                while (display.readAndDispatch()) {
                    // run queued asyncExec calls
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void dump(String name, Composite top) {
        List<String> texts = new ArrayList<>();
        collect(top, texts);
        out("ui: " + name + ": " + String.join(" | ", texts));
    }

    private static void collect(Control control, List<String> texts) {
        if (control instanceof Label && !((Label) control).getText().isBlank()) {
            texts.add(((Label) control).getText());
        } else if (control instanceof Button) {
            texts.add("[" + ((Button) control).getText() + "]");
        } else if (control instanceof Combo) {
            texts.add("<" + String.join(",", ((Combo) control).getItems()) + ">");
        } else if (control instanceof Table) {
            Table table = (Table) control;
            List<String> columns = new ArrayList<>();
            for (TableColumn c : table.getColumns()) columns.add(c.getText());
            List<String> first = new ArrayList<>();
            for (TableItem item : table.getItems()) first.add(item.getText(0));
            texts.add("{" + String.join("/", columns) + ": " + table.getItemCount() + " rows " + first + "}");
        }
        if (control instanceof Composite) {
            for (Control child : ((Composite) control).getChildren()) collect(child, texts);
        }
    }

    private static <T extends Control> T find(Composite top, Class<T> type, int index) {
        List<T> found = new ArrayList<>();
        findAll(top, type, found);
        return found.get(index);
    }

    private static <T extends Control> void findAll(Control control, Class<T> type, List<T> found) {
        if (type.isInstance(control)) found.add(type.cast(control));
        if (control instanceof Composite) {
            for (Control child : ((Composite) control).getChildren()) findAll(child, type, found);
        }
    }
}
