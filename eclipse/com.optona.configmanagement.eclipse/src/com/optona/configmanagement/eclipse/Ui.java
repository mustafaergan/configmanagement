package com.optona.configmanagement.eclipse;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.Text;

/** Small SWT helpers shared by the view, the dialogs and the preference pages. */
final class Ui {
    private Ui() {
    }

    /** Label text is shown literally: '&' would otherwise be read as a mnemonic marker. */
    static String plain(String text) {
        return text == null ? "" : text.replace("&", "&&");
    }

    static Label label(Composite parent, String text) {
        Label l = new Label(parent, SWT.NONE);
        l.setText(plain(text));
        return l;
    }

    /** A wrapped hint line below a field (theme colours are left alone so it stays readable in the dark theme). */
    static Label hint(Composite parent, String text, int span) {
        Label l = new Label(parent, SWT.WRAP);
        l.setText(plain(text));
        GridData gd = new GridData(SWT.FILL, SWT.TOP, true, false, span, 1);
        gd.widthHint = 420;
        l.setLayoutData(gd);
        return l;
    }

    static Button button(Composite parent, String text, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(text);
        b.addListener(SWT.Selection, e -> action.run());
        return b;
    }

    static Text field(Composite parent, int style) {
        Text t = new Text(parent, SWT.BORDER | style);
        t.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false));
        return t;
    }

    static TableColumn column(Table table, String title, int width) {
        TableColumn c = new TableColumn(table, SWT.LEFT);
        c.setText(title);
        c.setWidth(width);
        return c;
    }

    static int parseInt(String text, int fallback) {
        try {
            int v = Integer.parseInt(text.trim());
            return v >= 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
