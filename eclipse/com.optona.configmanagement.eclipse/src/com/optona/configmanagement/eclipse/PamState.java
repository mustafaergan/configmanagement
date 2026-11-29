package com.optona.configmanagement.eclipse;

import com.optona.configmanagement.core.PamSettings;

/**
 * Where the placeholder values come from. The URL (it carries the token) and the truststore password are kept in
 * secure storage; the other fields are ordinary workspace preferences.
 */
public final class PamState {
    public String url = "";
    public String dataField = "";
    public int connectTimeoutMs = 5000;
    public int readTimeoutMs = 15000;
    public String truststore = "";
    public String truststorePassword = "";
    public int cacheMinutes = 25;
    /** true: placeholder values come from the JSON entered by hand instead of the vault. */
    public boolean manual;

    public PamSettings toPamSettings() {
        return new PamSettings(
                url, dataField, connectTimeoutMs, readTimeoutMs,
                truststore.isBlank() ? null : truststore, truststorePassword.isEmpty() ? null : truststorePassword);
    }
}
