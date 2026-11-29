package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.BranchInfo;
import com.optona.configmanagement.core.FileStatus;
import com.optona.configmanagement.core.SettingRow;
import com.optona.configmanagement.core.Source;

/** The texts shown in the tables and on the buttons. No UI dependency, so they can be tested on a plain JVM. */
final class Labels {
    static final String MASK = "••••••••";

    private Labels() {
    }

    /**
     * The text of one cell of the settings table (SETTING / FILE / SOURCE / VALUE). Values that do not come from
     * the repository are masked unless "Show values" is on.
     */
    static String cell(SettingRow row, int column, boolean manualValues, boolean showValues) {
        Source source = row.getSource();
        switch (column) {
            case 0:
                return row.getKey();
            case 1:
                return row.getFile();
            case 2:
                if (manualValues && source == Source.PAM) return "MANUAL";
                if (manualValues && source == Source.PAM_MISSING) return "MANUAL ✗";
                return source.getLabel();
            default:
                if (source == Source.PAM_MISSING) return "UNRESOLVED  (" + row.getValue() + ")";
                if (!showValues && source != Source.REPO) return MASK;
                return row.getValue();
        }
    }

    /** STATUS column of the preview. */
    static String status(FileStatus status) {
        switch (status) {
            case WRITE:
                return "WRITE";
            case UNCHANGED:
                return "UNCHANGED";
            default:
                return "SKIP";
        }
    }

    /** OK button of the branch picker: choosing the branch you are already on only pulls it. */
    static String okButton(BranchInfo selection) {
        return selection != null && selection.getCurrent() ? "Pull" : "Switch";
    }
}
