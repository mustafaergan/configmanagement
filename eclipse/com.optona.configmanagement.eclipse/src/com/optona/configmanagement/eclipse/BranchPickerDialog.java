package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.BranchInfo;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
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

/** Branch picker with a search field: by group (release / feature / other), then newest to oldest by date. */
final class BranchPickerDialog extends Dialog {
    private static final List<String> ORDER = List.of("release", "feature", "other");

    private final int total;
    private final List<BranchInfo> all;
    private final List<BranchInfo> shown = new ArrayList<>();
    private Text search;
    private Table table;
    private BranchInfo selected;

    BranchPickerDialog(Shell parent, List<BranchInfo> branches) {
        super(parent);
        total = branches.size();
        all = new ArrayList<>(branches);
        all.sort(Comparator.<BranchInfo>comparingInt(b -> ORDER.indexOf(b.getGroup()))
                .thenComparing(BranchInfo::getDate, Comparator.reverseOrder()));
    }

    BranchInfo selected() {
        return selected;
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Select Branch (" + total + ")");
    }

    @Override
    protected boolean isResizable() {
        return true;
    }

    @Override
    protected Point getInitialSize() {
        Point p = super.getInitialSize();
        return new Point(Math.max(p.x, 560), Math.max(p.y, 480));
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        search = new Text(area, SWT.BORDER | SWT.SEARCH | SWT.ICON_SEARCH | SWT.ICON_CANCEL);
        search.setMessage("Search");
        search.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));

        table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE | SWT.V_SCROLL);
        GridData gd = new GridData(SWT.FILL, SWT.FILL, true, true);
        gd.heightHint = 320;
        table.setLayoutData(gd);
        Ui.column(table, "BRANCH", 330);
        Ui.column(table, "DATE", 100);
        Ui.column(table, "GROUP", 80);

        search.addListener(SWT.Modify, e -> filter());
        // Choosing the branch you are already on only pulls it.
        table.addListener(SWT.Selection, e -> updateOkButton());
        table.addListener(SWT.DefaultSelection, e -> {
            if (current() != null) okPressed();
        });
        filter();
        search.setFocus();
        return area;
    }

    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        createButton(parent, IDialogConstants.OK_ID, "Switch", true);
        createButton(parent, IDialogConstants.CANCEL_ID, "Cancel", false);
        updateOkButton();
    }

    private BranchInfo current() {
        int i = table.getSelectionIndex();
        return i < 0 || i >= shown.size() ? null : shown.get(i);
    }

    private void updateOkButton() {
        Button ok = getButton(IDialogConstants.OK_ID);
        if (ok == null) return;
        BranchInfo b = current();
        ok.setText(Labels.okButton(b));
        ok.setEnabled(b != null);
    }

    private void filter() {
        String q = search.getText().trim().toLowerCase(Locale.ROOT);
        shown.clear();
        table.removeAll();
        int cur = 0;
        for (BranchInfo b : all) {
            if (!q.isEmpty() && !b.getName().toLowerCase(Locale.ROOT).contains(q)) continue;
            if (b.getCurrent()) cur = shown.size();
            shown.add(b);
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(new String[] {
                (b.getCurrent() ? "✓ " : "    ") + b.getName(), b.getDate(), "[" + b.getGroup() + "]"});
        }
        if (!shown.isEmpty()) {
            table.setSelection(cur);
            table.showSelection();
        }
        updateOkButton();
    }

    @Override
    protected void okPressed() {
        selected = current();
        if (selected == null) return;
        super.okPressed();
    }
}
