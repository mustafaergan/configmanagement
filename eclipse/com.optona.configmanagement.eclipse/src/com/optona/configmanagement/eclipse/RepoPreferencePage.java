package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.Discovery;
import com.optona.configmanagement.core.RepoLayout;
import com.optona.configmanagement.core.SourceFile;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.CellEditor;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.EditingSupport;
import org.eclipse.jface.viewers.IStructuredSelection;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.TableViewerColumn;
import org.eclipse.jface.viewers.TextCellEditor;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;

/** Preferences | MyDebug Config Management | Repository and Target */
public final class RepoPreferencePage extends PreferencePage implements IWorkbenchPreferencePage {
    private Combo source;
    private Text rootDir;
    private Button browseRoot;
    private Text repoUrl;
    private Text cloneDir;
    private Button browseClone;
    private Text excluded;
    private Text commonDir;
    private Text appDir;
    private Text subPath;
    private Label targetHint;
    private Text jvmProperty;
    private Table fileChecks;
    private Text patterns;
    private TableViewer overridesViewer;
    private final List<RepoState.OverrideBean> overrides = new ArrayList<>();
    private Text overridesFile;
    private Button addIfMissing;
    private Button backup;

    @Override
    public void init(IWorkbench workbench) {
        // nothing to initialise
    }

    @Override
    protected Control createContents(Composite parent) {
        Composite c = new Composite(parent, SWT.NONE);
        GridLayout layout = new GridLayout(3, false);
        layout.marginWidth = 0;
        layout.marginHeight = 0;
        c.setLayout(layout);

        Ui.label(c, "Source:");
        source = new Combo(c, SWT.DROP_DOWN | SWT.READ_ONLY);
        source.setItems("Local folder", "Clone from Git");
        source.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        source.addListener(SWT.Selection, e -> syncEnabled());

        Ui.label(c, "Root folder:");
        rootDir = Ui.field(c, SWT.NONE);
        browseRoot = folderButton(c, rootDir, "Root Folder");
        Ui.label(c, "Repository URL (if Git):");
        repoUrl = wide(c);
        Ui.label(c, "Clone location (if Git):");
        cloneDir = Ui.field(c, SWT.NONE);
        browseClone = folderButton(c, cloneDir, "Clone Location");
        Ui.label(c, "Excluded folders:");
        excluded = wide(c);
        hint(c, "Comma-separated. These folders never appear in the environment list. Folders starting with \".\" "
                + "and empty folders are skipped anyway.");
        Ui.label(c, "Common folder name:");
        commonDir = wide(c);

        separator(c);
        Ui.label(c, "Application folder:");
        appDir = Ui.field(c, SWT.NONE);
        folderButton(c, appDir, "Application Folder");
        Ui.label(c, "Config sub-path:");
        subPath = wide(c);
        new Label(c, SWT.NONE);
        targetHint = new Label(c, SWT.NONE);
        targetHint.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 2, 1));
        appDir.addListener(SWT.Modify, e -> updateHint());
        subPath.addListener(SWT.Modify, e -> updateHint());
        Ui.label(c, "JVM property name:");
        jvmProperty = wide(c);
        hint(c, "The application finds its folder through -D<name>=<application folder>. The argument is shown after "
                + "writing so it can be added to a launch configuration; nothing is added automatically.");

        separator(c);
        Label filesLabel = Ui.label(c, "Files to write:");
        filesLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        fileChecks = new Table(c, SWT.CHECK | SWT.BORDER | SWT.V_SCROLL);
        GridData checksData = new GridData(SWT.FILL, SWT.FILL, true, false, 2, 1);
        checksData.heightHint = 110;
        fileChecks.setLayoutData(checksData);
        new Label(c, SWT.NONE);
        Button refreshFiles = Ui.button(c, "Refresh file list from repository", this::fillFileChecks);
        refreshFiles.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        hint(c, "An unchecked file is PROTECTED: it is never opened and never written.");
        Ui.label(c, "Additional protection patterns:");
        patterns = wide(c);
        hint(c, "Comma-separated; * and ? are allowed. Example: log4j2*, *.bak");

        separator(c);
        Label overridesLabel = Ui.label(c, "Override table:");
        overridesLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        overridesViewer = new TableViewer(c, SWT.BORDER | SWT.FULL_SELECTION | SWT.MULTI | SWT.V_SCROLL);
        Table table = overridesViewer.getTable();
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        GridData tableData = new GridData(SWT.FILL, SWT.FILL, true, false);
        tableData.heightHint = 110;
        table.setLayoutData(tableData);
        overridesViewer.setContentProvider(ArrayContentProvider.getInstance());
        overrideColumn("KEY", 150, o -> o.key, (o, v) -> o.key = v);
        overrideColumn("VALUE", 150, o -> o.value, (o, v) -> o.value = v);
        overrideColumn("FILE (empty = all)", 140, o -> o.file, (o, v) -> o.file = v);
        overridesViewer.setInput(overrides);
        Composite buttons = new Composite(c, SWT.NONE);
        GridLayout buttonLayout = new GridLayout(1, false);
        buttonLayout.marginWidth = 0;
        buttonLayout.marginHeight = 0;
        buttons.setLayout(buttonLayout);
        buttons.setLayoutData(new GridData(SWT.FILL, SWT.TOP, false, false));
        Ui.button(buttons, "Add", this::addOverride).setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        Ui.button(buttons, "Remove", this::removeOverrides)
                .setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        Ui.label(c, "Overrides file:");
        overridesFile = Ui.field(c, SWT.NONE);
        Ui.button(c, "Browse…", () -> {
            FileDialog d = new FileDialog(getShell(), SWT.OPEN);
            d.setText("Overrides File");
            String f = d.open();
            if (f != null) overridesFile.setText(f);
        });
        hint(c, "KEY=VALUE lines. Takes priority over the table.");

        addIfMissing = new Button(c, SWT.CHECK);
        addIfMissing.setText("Append override keys that are not in the files (\"add if missing\")");
        addIfMissing.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 3, 1));
        backup = new Button(c, SWT.CHECK);
        backup.setText("Create a .bak-{date} backup before writing");
        backup.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 3, 1));

        show(SettingsStore.repo());
        return c;
    }

    private Text wide(Composite c) {
        Text t = Ui.field(c, SWT.NONE);
        ((GridData) t.getLayoutData()).horizontalSpan = 2;
        return t;
    }

    private static void hint(Composite c, String text) {
        new Label(c, SWT.NONE);
        Ui.hint(c, text, 2);
    }

    private static void separator(Composite c) {
        Label l = new Label(c, SWT.SEPARATOR | SWT.HORIZONTAL);
        l.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 3, 1));
    }

    private Button folderButton(Composite c, Text target, String title) {
        return Ui.button(c, "Browse…", () -> {
            DirectoryDialog d = new DirectoryDialog(getShell());
            d.setText(title);
            if (!target.getText().isBlank()) d.setFilterPath(target.getText().trim());
            String f = d.open();
            if (f != null) target.setText(f);
        });
    }

    private void overrideColumn(String title, int width, Function<RepoState.OverrideBean, String> get,
            BiConsumer<RepoState.OverrideBean, String> set) {
        TableViewerColumn column = new TableViewerColumn(overridesViewer, SWT.LEFT);
        column.getColumn().setText(title);
        column.getColumn().setWidth(width);
        column.setLabelProvider(new ColumnLabelProvider() {
            @Override
            public String getText(Object element) {
                return get.apply((RepoState.OverrideBean) element);
            }
        });
        column.setEditingSupport(new EditingSupport(overridesViewer) {
            private final TextCellEditor editor = new TextCellEditor(overridesViewer.getTable());

            @Override
            protected CellEditor getCellEditor(Object element) {
                return editor;
            }

            @Override
            protected boolean canEdit(Object element) {
                return true;
            }

            @Override
            protected Object getValue(Object element) {
                return get.apply((RepoState.OverrideBean) element);
            }

            @Override
            protected void setValue(Object element, Object value) {
                set.accept((RepoState.OverrideBean) element, value == null ? "" : value.toString());
                overridesViewer.update(element, null);
            }
        });
    }

    private void addOverride() {
        RepoState.OverrideBean row = new RepoState.OverrideBean("", "", "");
        overrides.add(row);
        overridesViewer.refresh();
        overridesViewer.editElement(row, 0);
    }

    private void removeOverrides() {
        overridesViewer.applyEditorValue();
        IStructuredSelection selection = overridesViewer.getStructuredSelection();
        // Rows are removed by identity: two rows may hold equal text.
        for (Object o : selection.toList()) overrides.removeIf(x -> x == o);
        overridesViewer.refresh();
    }

    private void syncEnabled() {
        boolean git = source.getSelectionIndex() == 1;
        rootDir.setEnabled(!git);
        browseRoot.setEnabled(!git);
        repoUrl.setEnabled(git);
        cloneDir.setEnabled(git);
        browseClone.setEnabled(git);
    }

    private void updateHint() {
        String a = appDir.getText().trim();
        String full;
        if (a.isEmpty()) full = "";
        else {
            try {
                String sub = subPath.getText().trim();
                full = "Write target: " + (sub.isEmpty() ? Paths.get(a) : Paths.get(a).resolve(sub));
            } catch (RuntimeException e) {
                full = "Invalid path";
            }
        }
        targetHint.setText(Ui.plain(full));
        targetHint.setToolTipText(full.isEmpty() ? null : Ui.plain(full));
    }

    /** Unchecked files of the list plus the additional patterns. */
    private List<String> currentProtected() {
        List<String> out = new ArrayList<>();
        for (TableItem item : fileChecks.getItems()) {
            if (!item.getChecked()) out.add(item.getText());
        }
        out.addAll(ConfigService.csv(patterns.getText()));
        return out;
    }

    /**
     * Fills the list from the files of the last selected (otherwise the first) environment / instance. Files are
     * not opened; only their names are read, in a background job. Until the job is done the protected names stay
     * in the patterns field, so nothing is lost if the page is applied in between.
     */
    private void fillFileChecks() {
        String root = (source.getSelectionIndex() == 1 ? cloneDir.getText() : rootDir.getText()).trim();
        List<String> excludedNames = ConfigService.csv(excluded.getText());
        String common = commonDir.getText().trim();
        RepoState st = SettingsStore.repo();
        Async.run("Listing config files…", getShell().getDisplay(), monitor -> {
            List<String> names = new ArrayList<>();
            try {
                if (root.isEmpty()) return names;
                RepoLayout layout = new RepoLayout(
                        Paths.get(root), ConfigService.csvSet(String.join(",", excludedNames)),
                        common.isEmpty() ? "common" : common);
                List<String> envs = Discovery.INSTANCE.environments(layout);
                if (envs.isEmpty()) return names;
                String env = envs.contains(st.lastEnv) ? st.lastEnv : envs.get(0);
                List<String> instances = Discovery.INSTANCE.instances(layout, env);
                String instance = instances.contains(st.lastInstance)
                        ? st.lastInstance : (instances.isEmpty() ? null : instances.get(0));
                for (SourceFile f : Discovery.INSTANCE.collect(layout, env, instance, new ArrayList<>())) {
                    names.add(f.getName());
                }
            } catch (Exception e) {
                names.clear();
            }
            return names;
        }, (names, error) -> {
            if (fileChecks.isDisposed() || names == null) return;
            List<String> protectedNow = currentProtected();
            List<String> exact = new ArrayList<>();
            for (String p : protectedNow) exact.add(p.toLowerCase(Locale.ROOT));
            fileChecks.removeAll();
            for (String name : names) {
                TableItem item = new TableItem(fileChecks, SWT.NONE);
                item.setText(name);
                item.setChecked(!exact.contains(name.toLowerCase(Locale.ROOT)));
            }
            List<String> rest = new ArrayList<>();
            for (String p : protectedNow) {
                if (names.stream().noneMatch(n -> n.equalsIgnoreCase(p)) && !rest.contains(p)) rest.add(p);
            }
            patterns.setText(String.join(", ", rest));
        });
    }

    private RepoState snapshot() {
        overridesViewer.applyEditorValue();
        RepoState old = SettingsStore.repo();
        RepoState s = new RepoState();
        s.useGit = source.getSelectionIndex() == 1;
        s.rootDir = rootDir.getText().trim();
        s.repoUrl = repoUrl.getText().trim();
        s.cloneDir = cloneDir.getText().trim();
        s.excluded = excluded.getText().trim();
        s.commonDir = commonDir.getText().trim();
        s.appDir = appDir.getText().trim();
        s.subPath = subPath.getText().trim();
        s.jvmProperty = jvmProperty.getText().trim();
        s.protectedPatterns = currentProtected();
        for (RepoState.OverrideBean o : overrides) {
            if (!o.key.isBlank()) s.overrides.add(new RepoState.OverrideBean(o.key.trim(), o.value, o.file.trim()));
        }
        s.overridesFile = overridesFile.getText().trim();
        s.addIfMissing = addIfMissing.getSelection();
        s.backup = backup.getSelection();
        s.lastEnv = old.lastEnv;
        s.lastInstance = old.lastInstance;
        return s;
    }

    private void show(RepoState s) {
        source.select(s.useGit ? 1 : 0);
        rootDir.setText(s.rootDir);
        repoUrl.setText(s.repoUrl);
        cloneDir.setText(s.cloneDir);
        excluded.setText(s.excluded);
        commonDir.setText(s.commonDir);
        appDir.setText(s.appDir);
        subPath.setText(s.subPath);
        jvmProperty.setText(s.jvmProperty);
        overrides.clear();
        for (RepoState.OverrideBean o : s.overrides) overrides.add(new RepoState.OverrideBean(o.key, o.value, o.file));
        overridesViewer.refresh();
        overridesFile.setText(s.overridesFile);
        addIfMissing.setSelection(s.addIfMissing);
        backup.setSelection(s.backup);
        fileChecks.removeAll();
        patterns.setText(String.join(", ", s.protectedPatterns));
        syncEnabled();
        updateHint();
        fillFileChecks();
    }

    @Override
    public boolean performOk() {
        if (source == null) return true; // The page was never shown.
        SettingsStore.saveRepo(snapshot());
        SettingsStore.fireChanged();
        return true;
    }

    @Override
    protected void performDefaults() {
        show(new RepoState());
        super.performDefaults();
    }
}
