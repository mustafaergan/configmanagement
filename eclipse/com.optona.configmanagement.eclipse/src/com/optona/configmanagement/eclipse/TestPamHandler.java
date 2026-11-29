package com.optona.configmanagement.eclipse;

import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.handlers.HandlerUtil;

/** Command "MyDebug Config: Test PAM Connection": tests with the stored settings. */
public final class TestPamHandler extends AbstractHandler {

    private static final class Stored {
        PamState state;
        String manualJson;
    }

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        Shell shell = HandlerUtil.getActiveShellChecked(event);
        // Secure storage is read in a job; the test itself runs in a second one.
        Async.run("Reading secure storage…", shell.getDisplay(), monitor -> {
            Stored s = new Stored();
            SecretStore.Secrets secrets = SecretStore.load();
            s.state = SettingsStore.pamPlain();
            s.state.url = secrets.pamUrl;
            s.state.truststorePassword = secrets.truststorePassword;
            s.manualJson = secrets.manualJson;
            return s;
        }, (s, error) -> {
            if (shell.isDisposed()) return;
            if (error != null) {
                MessageDialog.openError(shell, Plugin.PRODUCT, "Secure storage could not be read.");
                return;
            }
            PamTester.test(shell, s.state, s.manualJson, null);
        });
        return null;
    }
}
