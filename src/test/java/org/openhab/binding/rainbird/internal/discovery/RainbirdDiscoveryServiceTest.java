package org.openhab.binding.rainbird.internal.discovery;

import static org.junit.jupiter.api.Assertions.*;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.Test;
import org.openhab.binding.rainbird.internal.RainbirdBindingConstants;
import org.openhab.core.config.discovery.DiscoveryListener;
import org.openhab.core.config.discovery.DiscoveryResult;
import org.openhab.core.config.discovery.DiscoveryService;
import org.openhab.core.thing.ThingTypeUID;
import org.openhab.core.thing.ThingUID;

import com.sun.net.httpserver.HttpServer;

/**
 * Tests for {@link RainbirdDiscoveryService}.
 */
@NonNullByDefault
class RainbirdDiscoveryServiceTest {

    @Test
    void unknownHostEmitsNoResultsAndNoError() {
        TestableDiscoveryService service = new TestableDiscoveryService(Map.of(), Map.of());
        List<DiscoveryResult> discovered = new CopyOnWriteArrayList<>();
        service.addDiscoveryListener(new RecordingDiscoveryListener(discovered, null));

        service.performScan();

        assertTrue(discovered.isEmpty());
    }

    @Test
    void resolvedHostWithoutOpenPortsEmitsNoResult() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        TestableDiscoveryService service = new TestableDiscoveryService(
                Map.of("RainBird.localdomain", loopback),
                Map.of());
        List<DiscoveryResult> discovered = new CopyOnWriteArrayList<>();
        service.addDiscoveryListener(new RecordingDiscoveryListener(discovered, null));

        service.performScan();

        assertTrue(discovered.isEmpty());
    }

    @Test
    void foreignServer404OnStickIsRejected() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", ex -> {
            byte[] msg = "Not Found".getBytes();
            ex.sendResponseHeaders(404, msg.length);
            ex.getResponseBody().write(msg);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            RainbirdDiscoveryService service = new RainbirdDiscoveryService(null);
            assertFalse(service.probeStickEndpoint("127.0.0.1", port, false));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void validStickEndpointOnHttpIsAccepted() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/stick", ex -> {
            ex.getRequestBody().readAllBytes();
            byte[] msg = "{}".getBytes();
            ex.sendResponseHeaders(200, msg.length);
            ex.getResponseBody().write(msg);
            ex.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            RainbirdDiscoveryService service = new RainbirdDiscoveryService(null);
            assertTrue(service.probeStickEndpoint("127.0.0.1", port, false));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void https8443DiscoveryPreservesSchemeAndUniqueUid() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        TestableDiscoveryService service = new TestableDiscoveryService(
                Map.of("RainBird.local", loopback),
                Map.of("127.0.0.1:8443:https", Boolean.TRUE));
        List<DiscoveryResult> discovered = new CopyOnWriteArrayList<>();
        CountDownLatch latch = new CountDownLatch(1);
        service.addDiscoveryListener(new RecordingDiscoveryListener(discovered, latch));

        service.startScan();

        assertTrue(latch.await(5, TimeUnit.SECONDS), "Discovery listener was not notified within timeout");
        assertEquals(1, discovered.size());
        DiscoveryResult result = discovered.get(0);
        assertEquals("https://127.0.0.1", result.getProperties().get(RainbirdBindingConstants.CONFIG_HOST));
        assertEquals(8443, ((Number) result.getProperties().get(RainbirdBindingConstants.CONFIG_PORT)).intValue());
        assertEquals("rainbird:bridge:controller_127_0_0_1", result.getThingUID().getAsString());
    }

    @Test
    void stripIpv6ScopeRemovesInterfaceZoneSuffix() {
        assertEquals("fe80::1", RainbirdDiscoveryService.stripIpv6Scope("fe80::1%eth0"));
        assertEquals("fe80::abcd:1234", RainbirdDiscoveryService.stripIpv6Scope("fe80::abcd:1234%12"));
        assertEquals("192.168.1.202", RainbirdDiscoveryService.stripIpv6Scope("192.168.1.202"));
        assertNull(RainbirdDiscoveryService.stripIpv6Scope(null));
    }

    private static final class TestableDiscoveryService extends RainbirdDiscoveryService {

        private final Map<String, InetAddress> hostMap;
        private final Map<String, Boolean> probeMap;

        TestableDiscoveryService(Map<String, InetAddress> hostMap, Map<String, Boolean> probeMap) {
            super(null);
            this.hostMap = hostMap;
            this.probeMap = probeMap;
        }

        @Override
        protected @Nullable InetAddress resolveHost(String hostname) {
            return hostMap.get(hostname);
        }

        @Override
        protected boolean probeStickEndpoint(String ip, int port, boolean https) {
            String key = ip + ":" + port + ":" + (https ? "https" : "http");
            return Boolean.TRUE.equals(probeMap.get(key));
        }
    }

    private static final class RecordingDiscoveryListener implements DiscoveryListener {

        private final List<DiscoveryResult> discovered;
        private final @Nullable CountDownLatch latch;

        RecordingDiscoveryListener(List<DiscoveryResult> discovered, @Nullable CountDownLatch latch) {
            this.discovered = discovered;
            this.latch = latch;
        }

        @Override
        public void thingDiscovered(DiscoveryService source, DiscoveryResult result) {
            discovered.add(result);
            if (latch != null) {
                latch.countDown();
            }
        }

        @Override
        public void thingRemoved(DiscoveryService source, ThingUID thingUID) {
        }

        @Override
        public java.util.@Nullable Collection<ThingUID> removeOlderResults(DiscoveryService source, Instant timestamp,
                java.util.@Nullable Collection<ThingTypeUID> thingTypeUIDs, @Nullable ThingUID bridgeUID) {
            return null;
        }
    }
}
