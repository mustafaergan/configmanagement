package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.ManualJsonProvider;
import com.optona.configmanagement.core.PamHttpProvider;
import java.util.Map;
import java.util.TreeSet;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.widgets.Shell;

/**
 * Tests the PAM connection, or checks the manual JSON when that source is selected. The result shows only the key
 * NAMES, never a value.
 */
final class PamTester {
    private PamTester() {
    }

    /**
     * @param state      complete settings (including the URL and the truststore password)
     * @param manualJson the manual JSON to check when the manual source is selected
     * @param whenDone   run on the UI thread after the result dialog is closed; may be null
     */
    static void test(Shell shell, PamState state, String manualJson, Runnable whenDone) {
        boolean manual = state.manual;
        Async.run(manual ? "Checking manual values…" : "Testing PAM connection…", shell.getDisplay(),
                monitor -> fetch(state, manualJson),
                (map, error) -> {
                    if (shell.isDisposed()) return;
                    if (error != null) {
                        // Only the messages of the core are shown: they never contain the URL or a value.
                        String text = Errors.isExpected(error)
                                ? Errors.text(error) : "Unexpected error (" + error.getClass().getSimpleName() + ").";
                        MessageDialog.openError(
                                shell, manual ? "Manual Values Are Not Valid" : "PAM Connection Failed", text);
                    } else {
                        MessageDialog.openInformation(
                                shell, manual ? "Manual Values Are Valid" : "PAM Connection Successful",
                                map.size() + " keys received:\n\n" + String.join("\n", new TreeSet<>(map.keySet())));
                    }
                    if (whenDone != null) whenDone.run();
                });
    }

    static Map<String, String> fetch(PamState state, String manualJson) {
        if (state.manual) return new ManualJsonProvider(manualJson == null ? "" : manualJson, state.dataField).fetch();
        return new PamHttpProvider(state.toPamSettings()).fetch();
    }
}
