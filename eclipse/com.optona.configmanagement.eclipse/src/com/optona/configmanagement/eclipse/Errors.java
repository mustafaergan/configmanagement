package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.ConfigException;
import com.optona.configmanagement.core.GitException;
import com.optona.configmanagement.core.PamException;
import java.io.IOException;

/**
 * Turns an exception into the text shown to the user. The core library is written in Kotlin and does not declare
 * its exceptions, so callers catch {@link Exception} and classify it here.
 */
public final class Errors {
    private Errors() {
    }

    /** True for the errors the core raises on purpose; their messages never contain secrets. */
    public static boolean isExpected(Throwable e) {
        return e instanceof ConfigException || e instanceof GitException || e instanceof PamException;
    }

    public static String text(Throwable e) {
        if (isExpected(e)) return e.getMessage() == null ? "Unknown error" : e.getMessage();
        if (e instanceof IOException) return "Could not read file: " + e.getMessage();
        return e.getMessage() == null ? e.toString() : e.getMessage();
    }
}
