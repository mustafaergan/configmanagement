package com.optona.configmanagement.eclipse;

/** Non-blocking feedback (the status line of the view); warnings are additionally shown in a dialog. */
interface Notifier {
    void info(String text);

    void warn(String text);
}
