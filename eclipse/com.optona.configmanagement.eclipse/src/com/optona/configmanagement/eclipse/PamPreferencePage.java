package com.optona.configmanagement.eclipse;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.preference.PreferencePage;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IWorkbench;
import org.eclipse.ui.IWorkbenchPreferencePage;

/**
 * Preferences | MyDebug Config Management: where the placeholder values come from.
 * The PAM URL, the truststore password and the manual JSON are read from and written to secure storage in a
 * background job; until they have been read their fields stay disabled and are never saved.
 */
public final class PamPreferencePage extends PreferencePage implements IWorkbenchPreferencePage {
    private Combo source;
    private Text manualJson;
    private Button loadFile;
    private Text url;
    private Text dataField;
    private Text connect;
    private Text read;
    private Text truststore;
    private Button browseTruststore;
    private Text truststorePassword;
    private Text cache;
    private Button test;

    /** The secrets as last read from secure storage; null until they have been read. */
    private SecretStore.Secrets stored;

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

        Ui.label(c, "Values come from:");
        source = new Combo(c, SWT.DROP_DOWN | SWT.READ_ONLY);
        source.setItems("PAM vault", "Manual JSON");
        source.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        source.addListener(SWT.Selection, e -> syncEnabled());

        Label manualLabel = Ui.label(c, "Manual values (JSON):");
        manualLabel.setLayoutData(new GridData(SWT.LEFT, SWT.TOP, false, false));
        manualJson = new Text(c, SWT.BORDER | SWT.MULTI | SWT.V_SCROLL | SWT.H_SCROLL);
        GridData jsonData = new GridData(SWT.FILL, SWT.FILL, true, false, 2, 1);
        jsonData.heightHint = 8 * manualJson.getLineHeight();
        jsonData.widthHint = 380;
        manualJson.setLayoutData(jsonData);
        new Label(c, SWT.NONE);
        loadFile = Ui.button(c, "Load from File…", this::loadFromFile);
        loadFile.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 2, 1));
        new Label(c, SWT.NONE);
        Ui.hint(c, "Used instead of the vault when \"Manual JSON\" is selected. A JSON object of key → value, "
                + "for example {\"DB_PASSWORD\": \"secret\"}. Kept in Eclipse secure storage, not in a settings file.", 2);

        Label separator = new Label(c, SWT.SEPARATOR | SWT.HORIZONTAL);
        separator.setLayoutData(new GridData(SWT.FILL, SWT.CENTER, true, false, 3, 1));

        Ui.label(c, "PAM URL:");
        url = Ui.field(c, SWT.NONE);
        span2(url);
        new Label(c, SWT.NONE);
        Ui.hint(c, "Full address, including the token. A single free-text value; it is never split into parts. "
                + "Kept in Eclipse secure storage.", 2);

        Ui.label(c, "Data field name:");
        dataField = Ui.field(c, SWT.NONE);
        span2(dataField);
        new Label(c, SWT.NONE);
        Ui.hint(c, "Response field holding the key→value map. If left empty, the root of the response is used.", 2);

        Ui.label(c, "Connect timeout (ms):");
        connect = Ui.field(c, SWT.NONE);
        span2(connect);
        Ui.label(c, "Read timeout (ms):");
        read = Ui.field(c, SWT.NONE);
        span2(read);

        Ui.label(c, "Truststore file:");
        truststore = Ui.field(c, SWT.NONE);
        browseTruststore = Ui.button(c, "Browse…", () -> {
            FileDialog d = new FileDialog(getShell(), SWT.OPEN);
            d.setText("Truststore File");
            String f = d.open();
            if (f != null) truststore.setText(f);
        });
        new Label(c, SWT.NONE);
        Ui.hint(c, "Only needed if you get a certificate error. JKS / PKCS12 or PEM (.pem, .crt, .cer). "
                + "May be left empty.", 2);

        Ui.label(c, "Truststore password:");
        truststorePassword = Ui.field(c, SWT.PASSWORD);
        span2(truststorePassword);
        Ui.label(c, "Cache duration (min):");
        cache = Ui.field(c, SWT.NONE);
        span2(cache);

        test = Ui.button(c, "Test Connection", this::runTest);
        test.setLayoutData(new GridData(SWT.LEFT, SWT.CENTER, false, false, 3, 1));

        showPlain(SettingsStore.pamPlain());
        loadSecrets();
        return c;
    }

    private static void span2(Control control) {
        ((GridData) control.getLayoutData()).horizontalSpan = 2;
    }

    private void showPlain(PamState s) {
        source.select(s.manual ? 1 : 0);
        dataField.setText(s.dataField);
        connect.setText(Integer.toString(s.connectTimeoutMs));
        read.setText(Integer.toString(s.readTimeoutMs));
        truststore.setText(s.truststore);
        cache.setText(Integer.toString(s.cacheMinutes));
        syncEnabled();
    }

    /** Secure storage must not be read on the UI thread. */
    private void loadSecrets() {
        Async.run("Reading secure storage…", getShell().getDisplay(), monitor -> SecretStore.load(),
                (secrets, error) -> {
                    if (getControl() == null || getControl().isDisposed()) return;
                    if (error != null) {
                        setErrorMessage("Secure storage could not be read; the PAM URL, the truststore password "
                                + "and the manual values cannot be edited.");
                        return;
                    }
                    stored = secrets;
                    url.setText(secrets.pamUrl);
                    truststorePassword.setText(secrets.truststorePassword);
                    manualJson.setText(secrets.manualJson);
                    syncEnabled();
                });
    }

    private void syncEnabled() {
        boolean manual = source.getSelectionIndex() == 1;
        boolean loaded = stored != null;
        manualJson.setEnabled(manual && loaded);
        loadFile.setEnabled(manual && loaded);
        url.setEnabled(!manual && loaded);
        truststorePassword.setEnabled(!manual && loaded);
        for (Control c : new Control[] {connect, read, truststore, browseTruststore, cache}) c.setEnabled(!manual);
        test.setText(manual ? "Check Values" : "Test Connection");
        test.setEnabled(loaded);
        test.getParent().layout(true);
    }

    private void loadFromFile() {
        FileDialog d = new FileDialog(getShell(), SWT.OPEN);
        d.setText("JSON File");
        String f = d.open();
        if (f == null) return;
        try {
            String text = new String(Files.readAllBytes(Paths.get(f)), StandardCharsets.UTF_8);
            manualJson.setText(text.startsWith("﻿") ? text.substring(1) : text);
        } catch (IOException | RuntimeException e) {
            MessageDialog.openError(getShell(), Plugin.PRODUCT, "Could not read file: " + e.getMessage());
        }
    }

    /** The form as settings, including the secret fields. */
    private PamState snapshot() {
        PamState s = new PamState();
        s.manual = source.getSelectionIndex() == 1;
        s.url = url.getText().trim();
        s.dataField = dataField.getText().trim();
        s.connectTimeoutMs = Ui.parseInt(connect.getText(), 5000);
        s.readTimeoutMs = Ui.parseInt(read.getText(), 15000);
        s.truststore = truststore.getText().trim();
        s.truststorePassword = truststorePassword.getText();
        s.cacheMinutes = Ui.parseInt(cache.getText(), 25);
        return s;
    }

    private void runTest() {
        test.setEnabled(false);
        PamTester.test(getShell(), snapshot(), manualJson.getText(), () -> {
            if (!test.isDisposed()) test.setEnabled(stored != null);
        });
    }

    @Override
    public boolean performOk() {
        if (source == null) return true; // The page was never shown.
        PamState s = snapshot();
        SettingsStore.savePam(s);
        if (stored != null) {
            SecretStore.Secrets now = new SecretStore.Secrets();
            now.pamUrl = s.url;
            now.truststorePassword = s.truststorePassword;
            now.manualJson = manualJson.getText();
            boolean changed = !now.pamUrl.equals(stored.pamUrl)
                    || !now.truststorePassword.equals(stored.truststorePassword)
                    || !now.manualJson.equals(stored.manualJson);
            if (changed) {
                stored = now.copy();
                SecretStore.remember(now);
                Async.run("Saving to secure storage…", getShell().getDisplay(), monitor -> {
                    SecretStore.save(now);
                    return null;
                }, (nothing, error) -> {
                    if (error != null) {
                        Plugin.log("Could not write secure storage (" + error.getClass().getSimpleName() + ").", null);
                        MessageDialog.openError(null, Plugin.PRODUCT,
                                "The secret settings could not be saved to secure storage.");
                    }
                    SettingsStore.fireChanged();
                });
                return true;
            }
        }
        SettingsStore.fireChanged();
        return true;
    }

    /** Restores the non-secret fields; the values kept in secure storage are left as they are. */
    @Override
    protected void performDefaults() {
        showPlain(new PamState());
        super.performDefaults();
    }
}
