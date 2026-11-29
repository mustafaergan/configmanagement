package com.optona.configmanagement.eclipse;

import org.eclipse.core.runtime.ILog;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Platform;
import org.eclipse.core.runtime.Status;
import org.osgi.framework.FrameworkUtil;

/** Bundle-wide constants and logging. Secrets and values are never passed to the log. */
final class Plugin {
    static final String ID = "com.optona.configmanagement.eclipse";
    static final String VIEW_ID = ID + ".view";
    static final String TITLE = "MyDebug Config";
    static final String PRODUCT = "MyDebug Config Management";

    private Plugin() {
    }

    static void log(String message, Throwable error) {
        ILog log = Platform.getLog(FrameworkUtil.getBundle(Plugin.class));
        log.log(new Status(error == null ? IStatus.INFO : IStatus.ERROR, ID, message, error));
    }
}
