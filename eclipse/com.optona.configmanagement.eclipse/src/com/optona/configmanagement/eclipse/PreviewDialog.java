package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.Resolution;
import com.optona.configmanagement.core.ResolvedFile;
import java.util.ArrayList;
import java.util.List;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.swt.widgets.Text;

/** Preview before writing. Nothing is written without confirmation. */
final class PreviewDialog extends Dialog {
    private final Resolution res;
    private final String branch;
    private final boolean manual;
    private boolean backupSelected;
    private Button backup;

    PreviewDialog(Shell parent, Resolution res, String branch, boolean manual, boolean backupDefault) {
        super(parent);
        this.res = res;
        this.branch = branch;
        this.manual = manual;
        this.backupSelected = backupDefault;
    }

    boolean backupSelected() {
        return backupSelected;
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Changes to Write");
    }

    @Override
    protected boolean isResizable() {
        return true;
    }

    @Override
    protected Point getInitialSize() {
        Point p = super.getInitialSize();
        return new Point(Math.max(p.x, 760), Math.max(p.y, 520));
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);

        Ui.label(area, "Target: " + res.getTargetDir());
        String envText = res.getInstance() == null ? res.getEnv() : res.getEnv() + " / " + res.getInstance();
        Ui.label(area, "Environment: " + envText + (branch == null ? "" : "    Branch: " + branch));

        Table table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE | SWT.V_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        GridData tableData = new GridData(SWT.FILL, SWT.FILL, true, true);
        tableData.heightHint = 200;
        table.setLayoutData(tableData);
        Ui.column(table, "FILE", 280);
        Ui.column(table, "STATUS", 110);
        Ui.column(table, "DETAILS", 300);
        for (ResolvedFile f : res.getFiles()) {
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(new String[] {f.getName(), Labels.status(f.getStatus()), f.getDetail()});
        }
        table.addListener(SWT.DefaultSelection, e -> {
            int i = table.getSelectionIndex();
            if (i >= 0) showDiff(res.getFiles().get(i));
        });

        Ui.label(area, "Resolved from " + (manual ? "manual values" : "PAM") + ": " + res.getResolvedKeys().size()
                + " keys   (" + res.getPlaceholderTotal() + " placeholders in the files)");
        Ui.label(area, "Overridden keys: " + res.getOverriddenKeys().size());

        List<String> notes = new ArrayList<>();
        if (res.getPamError() != null) notes.add("ERROR: " + res.getPamError() + "  — placeholders will be left as is.");
        for (String w : res.getWarnings()) notes.add("WARNING: " + w);
        if (!notes.isEmpty()) {
            Text text = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.WRAP | SWT.V_SCROLL);
            text.setText(String.join("\n", notes));
            GridData gd = new GridData(SWT.FILL, SWT.FILL, true, false);
            // Warnings are long and wrap: leave room for two lines each.
            gd.heightHint = Math.min(notes.size() * 2, 6) * text.getLineHeight() + 6;
            gd.widthHint = 600;
            text.setLayoutData(gd);
        }
        if (!res.getHasChanges()) Ui.label(area, "The target is already up to date; nothing to write.");

        backup = new Button(area, SWT.CHECK);
        backup.setText("Create a .bak-{date} backup before writing");
        backup.setSelection(backupSelected);
        Ui.hint(area, "Double-click a row to see the diff.", 1);
        return area;
    }

    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        Button ok = createButton(parent, IDialogConstants.OK_ID, "Write", true);
        ok.setEnabled(res.getHasChanges());
        createButton(parent, IDialogConstants.CANCEL_ID, "Cancel", false);
    }

    @Override
    protected void okPressed() {
        backupSelected = backup.getSelection();
        super.okPressed();
    }

    private void showDiff(ResolvedFile f) {
        byte[] out = f.getOutput();
        if (out == null) return; // A protected file is never opened.
        byte[] existing = f.getExisting();
        DiffViewer.open(getShell(), f.getName(), existing == null ? new byte[0] : existing, out,
                existing == null ? "Not in target" : "Current in target", "To be written");
    }
}
