package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.SettingsDiff;
import java.util.List;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableItem;

/** Shows which settings changed after a branch switch or pull (the areas to regression-test). */
final class SettingsDiffDialog extends Dialog {
    private final String heading;
    private final List<SettingsDiff.Row> rows;

    SettingsDiffDialog(Shell parent, String heading, List<SettingsDiff.Row> rows) {
        super(parent);
        this.heading = heading;
        this.rows = rows;
    }

    @Override
    protected void configureShell(Shell shell) {
        super.configureShell(shell);
        shell.setText("Setting Differences (" + rows.size() + ")");
    }

    @Override
    protected boolean isResizable() {
        return true;
    }

    @Override
    protected Point getInitialSize() {
        Point p = super.getInitialSize();
        return new Point(Math.max(p.x, 880), Math.max(p.y, 500));
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        Ui.label(area, heading);
        Table table = new Table(area, SWT.BORDER | SWT.FULL_SELECTION | SWT.V_SCROLL | SWT.H_SCROLL);
        table.setHeaderVisible(true);
        table.setLinesVisible(true);
        GridData gd = new GridData(SWT.FILL, SWT.FILL, true, true);
        gd.heightHint = 320;
        table.setLayoutData(gd);
        // The setting name is the longest cell; the kind column only holds one short word.
        Ui.column(table, "SETTING", 330);
        Ui.column(table, "BEFORE", 200);
        Ui.column(table, "AFTER", 200);
        Ui.column(table, "", 90);
        for (SettingsDiff.Row r : rows) {
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(new String[] {
                r.getKey(), r.getBefore() == null ? "-" : r.getBefore(), r.getAfter() == null ? "-" : r.getAfter(),
                r.getKind()});
        }
        return area;
    }

    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        createButton(parent, IDialogConstants.OK_ID, IDialogConstants.OK_LABEL, true);
    }
}
