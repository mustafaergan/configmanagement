package com.optona.configmanagement.eclipse;

import org.eclipse.swt.widgets.Composite;
import org.eclipse.ui.part.ViewPart;

/** Window | Show View | Other... | MyDebug | MyDebug Config */
public final class ConfigView extends ViewPart {
    private ConfigPanel panel;

    @Override
    public void createPartControl(Composite parent) {
        panel = new ConfigPanel(parent, SettingsStore.service());
    }

    @Override
    public void setFocus() {
        if (panel != null && !panel.control().isDisposed()) panel.control().setFocus();
    }

    ConfigPanel panel() {
        return panel;
    }
}
