package org.openhab.binding.rainbird.internal.config;

import org.eclipse.jdt.annotation.NonNullByDefault;

/**
 * Configuration object for the Rain Bird bridge.
 */
@NonNullByDefault
public class RainbirdConfiguration {

    /**
     * Explicit URL scheme ({@code http} or {@code https}) if specified, otherwise empty.
     */
    public String scheme = "";

    /**
     * Host name or IP address of the Rain Bird controller.
     */
    public String host = "";

    /**
     * TCP port used to connect to the controller.
     */
    public int port = 443;

    /**
     * Base path of the controller endpoint. Defaults to {@code /stick}.
     */
    public String basePath = "/stick";

    /**
     * Request timeout in milliseconds.
     */
    public int timeoutMillis = 15000;

    /**
     * Selected controller model.
     */
    public String controllerModel = "RC2";

    /**
     * Password that protects the Rain Bird controller.
     */
    public String password = "";

    /**
     * Polling interval in seconds.
     */
    public int pollingInterval = 30;

    /**
     * Local countdown update interval in seconds for {@code zoneRemainingX} (0 disables intermediate ticks).
     */
    public int countdownIntervalSeconds = 1;

    /**
     * Allow self-signed TLS certificates for local HTTPS stick communication.
     */
    public boolean allowSelfSignedCertificates = false;

    /**
     * Optional SHA-256 certificate fingerprint (hex) for pinning local HTTPS sticks.
     */
    public String sslCertificateFingerprint = "";

    /**
     * Optional Rain Bird cloud metadata lookup (disabled by default for local-only operation).
     */
    public boolean cloudMode = false;
}
