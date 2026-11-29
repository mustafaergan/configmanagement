package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.Discovery;
import com.optona.configmanagement.core.RepoLayout;
import com.optona.configmanagement.core.Resolution;
import com.optona.configmanagement.core.SettingRow;
import com.optona.configmanagement.core.Summary;
import com.optona.configmanagement.core.WriteReport;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.viewers.ArrayContentProvider;
import org.eclipse.jface.viewers.ColumnLabelProvider;
import org.eclipse.jface.viewers.TableViewer;
import org.eclipse.jface.viewers.TableViewerColumn;
import org.eclipse.jface.viewers.Viewer;
import org.eclipse.jface.viewers.ViewerComparator;
import org.eclipse.jface.window.Window;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.RowLayout;
import org.eclipse.swt.program.Program;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;

/** The working screen: branch, environment / instance, the actions and the settings table. */
final class ConfigPanel implements Notifier {
    static final String[] COLUMNS = {"SETTING", "FILE", "SOURCE", "VALUE"};
    private static final String EMPTY_HINT = "Pick an environment and instance, then Resolve and Write";

    private final ConfigService service;
    private final Composite root;
    private final Display display;
    private final Label branchLabel;
    private final Combo envCombo;
    private final Combo instanceCombo;
    private final Button showValues;
    private final Label status;
    private final TableViewer viewer;
    private final Runnable settingsListener = this::reload;

    private Map<String, List<String>> instancesByEnv = Map.of();
    private boolean manualValues;
    private boolean loading;
    private int sortColumn = -1;
    private boolean sortDescending;

    /** What a rescan of the repository found. */
    private static final class Scan {
        final Map<String, List<String>> instancesByEnv = new LinkedHashMap<>();
        String branch;
        String error;
    }

    /** The result of a resolve job. */
    private static final class Resolved {
        Resolution resolution;
        String branch;
        boolean manual;
        boolean backupDefault;
    }

    ConfigPanel(Composite parent, ConfigService service) {
        this.service = service;
        this.display = parent.getDisplay();
        root = new Composite(parent, SWT.NONE);
        GridLayout layout = new GridLayout(1, false);
        layout.verticalSpacing = 2;
        root.setLayout(layout);

        Composite row1 = row(root);
        branchLabel = Ui.label(row1, "Branch: -");
        Ui.button(row1, "Refresh / Branch…", this::branchFlow);
        Ui.label(row1, "   Environment:");
        envCombo = new Combo(row1, SWT.DROP_DOWN | SWT.READ_ONLY);
        Ui.label(row1, "Instance:");
        instanceCombo = new Combo(row1, SWT.DROP_DOWN | SWT.READ_ONLY);

        Composite row2 = row(root);
        Ui.button(row2, "Resolve and Write", () -> resolve(true, false));
        Ui.button(row2, "Resolve Without PAM", () -> resolve(false, false));
        Button refetch = Ui.button(row2, "Refetch from PAM", () -> resolve(true, true));
        refetch.setToolTipText("Ignores the cache and fetches from the vault again");
        Ui.button(row2, "Open Output", this::openOutput);
        Ui.button(row2, "Settings…", this::openSettings);
        showValues = new Button(row2, SWT.CHECK);
        showValues.setText("Show values");
        showValues.setSelection(true);

        status = new Label(root, SWT.NONE);
        status.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        status.setText(EMPTY_HINT);

        viewer = new TableViewer(root, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        Table table = viewer.getTable();
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        table.setLayoutData(new GridData(SWT.FILL, SWT.FILL, true, true));
        viewer.setContentProvider(ArrayContentProvider.getInstance());
        // The last column (VALUE) takes whatever width is left.
        table.addListener(SWT.Resize, e -> {
            int used = 0;
            int last = table.getColumnCount() - 1;
            for (int i = 0; i < last; i++) used += table.getColumn(i).getWidth();
            int free = table.getClientArea().width - used;
            if (last >= 0 && free > 200) table.getColumn(last).setWidth(free);
        });
        int[] widths = {280, 190, 100, 420};
        for (int i = 0; i < COLUMNS.length; i++) {
            int index = i;
            TableViewerColumn c = new TableViewerColumn(viewer, SWT.LEFT);
            c.getColumn().setText(COLUMNS[i]);
            c.getColumn().setWidth(widths[i]);
            c.getColumn().addListener(SWT.Selection, e -> sortBy(index));
            c.setLabelProvider(new ColumnLabelProvider() {
                @Override
                public String getText(Object element) {
                    return Labels.cell((SettingRow) element, index, manualValues, showValues.getSelection());
                }
            });
        }
        viewer.setComparator(new ViewerComparator() {
            @Override
            public int compare(Viewer v, Object a, Object b) {
                if (sortColumn < 0) return 0;
                boolean show = showValues.getSelection();
                int c = Labels.cell((SettingRow) a, sortColumn, manualValues, show)
                        .compareToIgnoreCase(Labels.cell((SettingRow) b, sortColumn, manualValues, show));
                return sortDescending ? -c : c;
            }
        });
        viewer.setInput(List.of());

        envCombo.addListener(SWT.Selection, e -> {
            if (!loading) {
                fillInstances(null);
                remember();
            }
        });
        instanceCombo.addListener(SWT.Selection, e -> {
            if (!loading) remember();
        });
        showValues.addListener(SWT.Selection, e -> viewer.refresh());

        SettingsStore.addListener(settingsListener);
        root.addDisposeListener(e -> SettingsStore.removeListener(settingsListener));
        reload();
    }

    private static Composite row(Composite parent) {
        Composite c = new Composite(parent, SWT.NONE);
        RowLayout layout = new RowLayout(SWT.HORIZONTAL);
        layout.center = true;
        layout.spacing = 8;
        layout.marginTop = 2;
        layout.marginBottom = 2;
        c.setLayout(layout);
        c.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        return c;
    }

    Control control() {
        return root;
    }

    private void sortBy(int column) {
        if (sortColumn == column) sortDescending = !sortDescending;
        else {
            sortColumn = column;
            sortDescending = false;
        }
        Table table = viewer.getTable();
        TableColumn c = table.getColumn(column);
        table.setSortColumn(c);
        table.setSortDirection(sortDescending ? SWT.DOWN : SWT.UP);
        viewer.refresh();
    }

    private Shell shell() {
        return root.getShell();
    }

    private void setStatus(String text) {
        if (status.isDisposed()) return;
        String t = text == null ? "" : text;
        status.setText(Ui.plain(t.replace('\n', ' ')));
        status.setToolTipText(t.isEmpty() ? null : Ui.plain(t));
    }

    @Override
    public void info(String text) {
        setStatus(text);
    }

    @Override
    public void warn(String text) {
        setStatus(text);
        if (!root.isDisposed()) MessageDialog.openWarning(shell(), Plugin.PRODUCT, text);
    }

    /** Rescans the environment / instance lists and the branch in the background. */
    void reload() {
        if (root.isDisposed()) return;
        if (Display.getCurrent() == null) {
            display.asyncExec(this::reload);
            return;
        }
        Async.run("Scanning config repository…", display, monitor -> {
            Scan scan = new Scan();
            try {
                RepoLayout layout = service.layout();
                for (String env : Discovery.INSTANCE.environments(layout)) {
                    scan.instancesByEnv.put(env, new ArrayList<>(Discovery.INSTANCE.instances(layout, env)));
                }
            } catch (Exception e) {
                scan.error = Errors.text(e);
            }
            scan.branch = service.currentBranch();
            return scan;
        }, (scan, error) -> {
            if (root.isDisposed() || scan == null) return;
            RepoState st = service.settings();
            instancesByEnv = scan.instancesByEnv;
            loading = true;
            try {
                envCombo.removeAll();
                instanceCombo.removeAll();
                List<String> envs = new ArrayList<>(instancesByEnv.keySet());
                envs.forEach(envCombo::add);
                if (scan.error != null) {
                    setStatus(scan.error);
                } else if (!envs.isEmpty()) {
                    envCombo.select(Math.max(0, envs.indexOf(st.lastEnv)));
                    setStatus(envs.size() + " environments found.");
                } else {
                    setStatus("No environments found in the root folder.");
                }
            } finally {
                loading = false;
            }
            fillInstances(st.lastInstance);
            branchLabel.setText(Ui.plain("Branch: " + (scan.branch == null ? "-" : scan.branch)));
            root.layout(true, true);
        });
    }

    private void fillInstances(String preferred) {
        loading = true;
        try {
            instanceCombo.removeAll();
            String env = selected(envCombo);
            if (env == null) return;
            List<String> list = instancesByEnv.getOrDefault(env, List.of());
            list.forEach(instanceCombo::add);
            if (!list.isEmpty()) instanceCombo.select(Math.max(0, list.indexOf(preferred)));
            instanceCombo.getParent().layout(true);
        } finally {
            loading = false;
        }
    }

    private static String selected(Combo combo) {
        int i = combo.getSelectionIndex();
        return i < 0 ? null : combo.getItem(i);
    }

    private void remember() {
        SettingsStore.rememberSelection(selected(envCombo), selected(instanceCombo));
    }

    void branchFlow() {
        BranchFlow.run(shell(), service, this);
    }

    void resolve(boolean usePam, boolean refresh) {
        String env = selected(envCombo);
        if (env == null) {
            String text = status.getText().isBlank() || EMPTY_HINT.equals(status.getText())
                    ? "No environment selected." : status.getText();
            MessageDialog.openWarning(shell(), Plugin.TITLE, text);
            return;
        }
        String instance = selected(instanceCombo);
        remember();
        Async.run("Resolving config…", display, monitor -> {
            Resolved r = new Resolved();
            r.resolution = service.resolve(env, instance, usePam, refresh);
            r.branch = service.currentBranch();
            r.manual = SettingsStore.pamPlain().manual;
            r.backupDefault = service.settings().backup;
            return r;
        }, (r, error) -> {
            if (root.isDisposed()) return;
            if (error != null) {
                if (!Errors.isExpected(error) && !(error instanceof java.io.IOException)) {
                    Plugin.log("Resolve failed (" + error.getClass().getSimpleName() + ").", null);
                }
                MessageDialog.openError(shell(), Plugin.TITLE, Errors.text(error));
                return;
            }
            manualValues = r.manual;
            viewer.setInput(r.resolution.getSettings());
            PreviewDialog dialog = new PreviewDialog(shell(), r.resolution, r.branch, r.manual, r.backupDefault);
            if (dialog.open() != Window.OK) {
                setStatus("Preview closed; nothing was written.");
                return;
            }
            write(r.resolution, r.branch, dialog.backupSelected());
        });
    }

    private void write(Resolution res, String branch, boolean backup) {
        Async.run("Writing config…", display, monitor -> {
            WriteReport report = service.write(res, backup);
            if (!report.getWritten().isEmpty()) WorkspaceRefresh.refresh(res.getTargetDir());
            List<String> lines = new ArrayList<>();
            for (String line : Summary.INSTANCE.lines(res, report, "", branch, service.jvmArgument())) {
                lines.add(line.trim());
            }
            return lines;
        }, (lines, error) -> {
            if (root.isDisposed()) return;
            if (error != null) {
                MessageDialog.openError(shell(), "Write Failed", Errors.text(error));
                return;
            }
            String all = String.join("\n", lines);
            setStatus(String.join("  ·  ", lines.subList(0, Math.min(4, lines.size()))));
            status.setToolTipText(Ui.plain(all));
            if (res.getPamError() != null || !res.getWarnings().isEmpty()) {
                MessageDialog.openWarning(shell(), Plugin.PRODUCT, all);
            }
        });
    }

    private void openOutput() {
        try {
            Path dir = service.targetDir();
            if (Files.isDirectory(dir)) Program.launch(dir.toString());
            else MessageDialog.openInformation(shell(), Plugin.TITLE, "The target folder does not exist yet: " + dir);
        } catch (Exception e) {
            MessageDialog.openError(shell(), Plugin.TITLE, Errors.text(e));
        }
    }

    /** Opens the plugin's preference pages (values source, repository and target). */
    private void openSettings() {
        org.eclipse.ui.dialogs.PreferencesUtil.createPreferenceDialogOn(
                root.getShell(), "com.optona.configmanagement.eclipse.preferences",
                new String[] {"com.optona.configmanagement.eclipse.preferences",
                        "com.optona.configmanagement.eclipse.preferences.repo"}, null).open();
    }
}
