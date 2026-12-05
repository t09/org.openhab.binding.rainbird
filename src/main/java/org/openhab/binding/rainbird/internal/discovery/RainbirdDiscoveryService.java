package org.openhab.binding.rainbird.internal.discovery;

import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.BINDING_ID;
import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.BRIDGE_TYPE_UID;
import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.CONFIG_HOST;
import static org.openhab.binding.rainbird.internal.RainbirdBindingConstants.CONFIG_PORT;

import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.config.discovery.AbstractDiscoveryService;
import org.openhab.core.config.discovery.DiscoveryResult;
import org.openhab.core.config.discovery.DiscoveryResultBuilder;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;
import org.osgi.service.component.annotations.Activate;
import org.osgi.service.component.annotations.Component;
import org.osgi.service.component.annotations.Deactivate;
import org.osgi.service.component.annotations.Modified;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Discovery service that checks well-known local Rain Bird controller hostnames
 * and verifies that the {@code /stick} endpoint responds before emitting a result.
 */
@Component(service = org.openhab.core.config.discovery.DiscoveryService.class, immediate = true, configurationPid = BINDING_ID)
@NonNullByDefault
public class RainbirdDiscoveryService extends AbstractDiscoveryService {

    private static final ThingTypeUID BRIDGE_UID = BRIDGE_TYPE_UID;
    private static final List<String> CANDIDATE_HOSTNAMES = List.of("RainBird.localdomain", "RainBird.local",
            "RainBird");
    private static final int[][] CANDIDATE_ENDPOINTS = {
            { 443, 1 },
            { 80, 0 },
            { 8443, 1 },
            { 81, 0 },
            { 8080, 0 }
    };
    private static final int CONNECT_TIMEOUT_MS = 1000;
    private static final int HTTP_PROBE_TIMEOUT_MS = 1500;

    private final Logger logger = LoggerFactory.getLogger(RainbirdDiscoveryService.class);

    @Activate
    public RainbirdDiscoveryService(@Nullable Map<String, Object> configProperties) {
        super(Set.of(BRIDGE_UID), 10, false);
        activate(configProperties);
    }

    @Override
    protected void startScan() {
        scheduler.execute(this::performScan);
    }

    void performScan() {
        try {
            Set<String> resolvedIps = new LinkedHashSet<>();
            for (String hostname : CANDIDATE_HOSTNAMES) {
                InetAddress address = resolveHost(hostname);
                if (address != null) {
                    String ip = stripIpv6Scope(address.getHostAddress());
                    if (ip != null && !ip.isBlank()) {
                        resolvedIps.add(ip);
                    }
                }
            }

            for (String ip : resolvedIps) {
                discoverEndpointForIp(ip);
            }
        } catch (Exception e) {
            logger.debug("Error during Rain Bird discovery scan", e);
        } finally {
            stopScan();
        }
    }

    private void discoverEndpointForIp(String ip) {
        for (int[] candidate : CANDIDATE_ENDPOINTS) {
            int port = candidate[0];
            boolean https = candidate[1] == 1;
            if (probeStickEndpoint(ip, port, https)) {
                Map<String, Object> properties = new HashMap<>();
                String hostConfig = (https && port != 443) ? ("https://" + formatHostForUri(ip)) : ip;
                properties.put(CONFIG_HOST, hostConfig);
                properties.put(CONFIG_PORT, BigDecimal.valueOf(port));

                String uidSuffix = ip.replaceAll("[^A-Za-z0-9_-]", "_");
                ThingUID thingUID = new ThingUID(BRIDGE_UID, "controller_" + uidSuffix);
                DiscoveryResult result = DiscoveryResultBuilder.create(thingUID).withProperties(properties)
                        .withRepresentationProperty(CONFIG_HOST)
                        .withLabel("Rain Bird Controller (" + ip + ")").build();
                thingDiscovered(result);
                return;
            }
        }
        logger.debug("Resolved Rain Bird candidate host {} but no /stick endpoint responded", ip);
    }

    protected @Nullable InetAddress resolveHost(String hostname) {
        try {
            return InetAddress.getByName(hostname);
        } catch (UnknownHostException e) {
            logger.debug("Could not resolve {}: {}", hostname, e.getMessage());
            return null;
        }
    }

    protected boolean probeStickEndpoint(String ip, int port, boolean https) {
        if (!isTcpPortOpen(ip, port)) {
            return false;
        }
        HttpURLConnection connection = null;
        try {
            String scheme = https ? "https" : "http";
            URI uri = new URI(scheme, null, ip, port, "/stick", null, null);
            connection = (HttpURLConnection) uri.toURL().openConnection();
            if (connection instanceof HttpsURLConnection httpsConnection) {
                configureDiscoveryTls(httpsConnection);
            }
            connection.setConnectTimeout(HTTP_PROBE_TIMEOUT_MS);
            connection.setReadTimeout(HTTP_PROBE_TIMEOUT_MS);
            connection.setInstanceFollowRedirects(false);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            byte[] probeBody = "{}".getBytes(StandardCharsets.UTF_8);
            connection.setFixedLengthStreamingMode(probeBody.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(probeBody);
            }
            int status = connection.getResponseCode();
            return status >= 200 && status < 600 && status != 404 && !(status >= 300 && status < 400);
        } catch (Exception e) {
            logger.debug("Endpoint probe failed for {}://{}:{}/stick: {}", https ? "https" : "http", ip,
                    Integer.valueOf(port), e.getMessage());
            return false;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static boolean isTcpPortOpen(String ip, int port) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(ip, port), CONNECT_TIMEOUT_MS);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static void configureDiscoveryTls(HttpsURLConnection httpsConnection) throws Exception {
        TrustManager[] trustAllForDiscoveryProbe = new TrustManager[] { new X509ExtendedTrustManager() {
            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            @Override
            public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType) {
            }

            @Override
            public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                    @Nullable Socket socket) {
            }

            @Override
            public void checkClientTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                    @Nullable SSLEngine engine) {
            }

            @Override
            public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType) {
            }

            @Override
            public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                    @Nullable Socket socket) {
            }

            @Override
            public void checkServerTrusted(X509Certificate @Nullable [] certs, @Nullable String authType,
                    @Nullable SSLEngine engine) {
            }
        } };
        SSLContext sc = SSLContext.getInstance("TLS");
        sc.init(null, trustAllForDiscoveryProbe, new SecureRandom());
        httpsConnection.setSSLSocketFactory(sc.getSocketFactory());
        httpsConnection.setHostnameVerifier((hostname, session) -> true);
    }

    static @Nullable String stripIpv6Scope(@Nullable String hostAddress) {
        if (hostAddress == null) {
            return null;
        }
        int pct = hostAddress.indexOf('%');
        return pct > 0 ? hostAddress.substring(0, pct) : hostAddress;
    }

    private static String formatHostForUri(String ip) {
        return ip.contains(":") && !ip.startsWith("[") ? "[" + ip + "]" : ip;
    }

    @Modified
    protected void modified(@Nullable Map<String, Object> configProperties) {
        super.modified(configProperties);
    }

    @Deactivate
    protected void deactivate() {
        super.deactivate();
    }
}
