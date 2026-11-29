package com.optona.configmanagement.eclipse;

import java.util.ArrayList;
import java.util.List;

/** Repository and target settings (workspace level). There are no organization- or product-specific defaults. */
public final class RepoState {

    /** One row of the override table. An empty file means "all non-XML files". */
    public static final class OverrideBean {
        public String key;
        public String value;
        public String file;

        public OverrideBean(String key, String value, String file) {
            this.key = key == null ? "" : key;
            this.value = value == null ? "" : value;
            this.file = file == null ? "" : file;
        }
    }

    public boolean useGit;
    public String rootDir = "";
    public String repoUrl = "";
    public String cloneDir = "";
    public String excluded = ".git, .idea";
    public String commonDir = "common";
    public String appDir = "";
    public String subPath = "";
    /** Name of the JVM property that points the application at the application folder (-D<name>=<appDir>). */
    public String jvmProperty = "app.dir";
    public List<String> protectedPatterns = new ArrayList<>();
    public List<OverrideBean> overrides = new ArrayList<>();
    public String overridesFile = "";
    public boolean addIfMissing;
    public boolean backup = true;
    public String lastEnv = "";
    public String lastInstance = "";

    /** Effective root folder: the clone location if the Git source is selected. */
    public String effectiveRoot() {
        return useGit ? cloneDir : rootDir;
    }
}
