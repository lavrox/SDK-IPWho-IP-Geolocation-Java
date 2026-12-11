package com.ipwho;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs against a local stand-in server that replays recorded API responses.
 * No API key and no network access are needed.
 */
class IpWhoClientTest {
    private static final String KEY = "sk.test_secret_value";

    private HttpServer server;
    private String url;
    private IpWhoClient client;
    private final List<String> targets = new ArrayList<>();
    private final List<String> authorizations = new ArrayList<>();
    private final List<String> userAgents = new ArrayList<>();
    private volatile int status;
    private volatile String body;

    @BeforeEach
    void start() throws IOException {
        reply(200, fixture("lookup"));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            targets.add(exchange.getRequestURI().toString());
            authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
            userAgents.add(exchange.getRequestHeaders().getFirst("User-Agent"));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        url = "http://127.0.0.1:" + server.getAddress().getPort();
        client = clientFor(KEY, url);
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    private static IpWhoClient clientFor(String key, String baseUrl) {
        HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        return new IpWhoClient(key, baseUrl, http, Duration.ofSeconds(5));
    }

    private void reply(int status, String body) {
        this.status = status;
        this.body = body;
    }

    private static String fixture(String name) throws IOException {
        try (InputStream in = IpWhoClientTest.class.getResourceAsStream("/" + name + ".json")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void keyIsInTheHeaderAndNeverInTheUrl() throws IOException {
        client.lookup("8.8.8.8");
        client.me();
        reply(200, fixture("bulk"));
        client.bulk(List.of("8.8.8.8", "1.1.1.1"));

        assertEquals(3, targets.size());
        for (int i = 0; i < targets.size(); i++) {
            assertEquals("Bearer " + KEY, authorizations.get(i));
            assertEquals("ipwho-java-sdk/2.0.0", userAgents.get(i));
            assertFalse(targets.get(i).contains(KEY), targets.get(i));
            assertFalse(targets.get(i).toLowerCase().contains("apikey"), targets.get(i));
        }
    }

    @Test
    void lookupMapsTheResponse() {
        IpGeoResponse.GeoData data = client.lookup("8.8.8.8").getData();
        assertEquals("/ip/8.8.8.8", targets.get(0));
        assertEquals("8.8.8.8", data.getIp());
        assertEquals("United States", data.getGeoLocation().getCountry());
        assertEquals("US", data.getGeoLocation().getCountryCode());
        assertEquals("+1", data.getGeoLocation().getDialCode());
        assertEquals(15169, data.getConnection().getAsnNumber().intValue());
        assertEquals("America/Chicago", data.getTimezone().getTimeZone());
        assertEquals("USD", data.getCurrency().getCode());
    }

    @Test
    void lookupAcceptsANullCurrency() throws IOException {
        reply(200, fixture("lookup-null-currency"));
        IpGeoResponse.GeoData data = client.lookup("1.1.1.1").getData();
        assertEquals("1.1.1.1", data.getIp());
        assertNull(data.getCurrency());
    }

    @Test
    void bulkReturnsTheDataForEveryAddress() throws IOException {
        reply(200, fixture("bulk"));
        List<IpGeoResponse> rows = client.bulk(List.of("8.8.8.8", "1.1.1.1", "192.168.0.1", "9.9.9.9"));
        assertEquals(List.of("8.8.8.8", "1.1.1.1", "192.168.0.1", "9.9.9.9"),
                rows.stream().map(row -> row.getData().getIp()).collect(Collectors.toList()));

        assertTrue(rows.get(0).isSuccess());
        assertEquals("United States", rows.get(0).getData().getGeoLocation().getCountry());
        assertEquals(15169, rows.get(0).getData().getConnection().getAsnNumber().intValue());

        assertTrue(rows.get(1).isSuccess());
        assertNull(rows.get(1).getData().getCurrency());

        assertFalse(rows.get(2).isSuccess());
        assertNull(rows.get(2).getData().getGeoLocation());
        assertEquals("Reserved range/Invalid IP address", rows.get(2).getMessage());

        assertFalse(rows.get(3).isSuccess());
        assertTrue(rows.get(3).getMessage().contains("quota"));
    }

    @Test
    void fieldsAndFormatAreTheOnlyQueryParameters() {
        client.lookup("8.8.8.8", null, "geoLocation,timezone");
        assertEquals("/ip/8.8.8.8?get=geoLocation%2Ctimezone", targets.get(0));
        reply(200, "ip,8.8.8.8");
        assertEquals("ip,8.8.8.8", client.lookup("8.8.8.8", "csv", null).getData().getIp());
        assertEquals("/ip/8.8.8.8?format=csv", targets.get(1));
    }

    @Test
    void httpErrors() {
        reply(404, "{\"success\":false,\"message\":\"Reserved range/Invalid IP address\"}");
        assertThrows(NotFoundException.class, () -> client.lookup("8.8.8.8"));
        reply(429, "{\"error\":\"rate_limit_exceeded\"}");
        assertThrows(RateLimitException.class, () -> client.lookup("8.8.8.8"));
        reply(401, "{\"error\":\"invalid_api_key\"}");
        IpWhoException error = assertThrows(IpWhoException.class, () -> client.lookup("8.8.8.8"));
        assertEquals(401, error.getStatusCode());
        assertEquals("invalid_api_key", error.getMessage());
        assertFalse(error.getMessage().contains(KEY));
    }

    @Test
    void connectionFailureThrowsWithoutTheKey() {
        IpWhoException error = assertThrows(IpWhoException.class,
                () -> clientFor(KEY, "http://127.0.0.1:1").lookup("8.8.8.8"));
        assertEquals(0, error.getStatusCode());
        assertFalse(String.valueOf(error.getMessage()).contains(KEY));
        assertFalse(String.valueOf(error.getCause()).contains(KEY));
    }

    @Test
    void keyWithSurroundingWhitespaceIsTrimmed() {
        clientFor("  " + KEY + "\n", url).lookup("8.8.8.8");
        assertEquals("Bearer " + KEY, authorizations.get(0));
    }

    @Test
    void keyWithInvalidCharactersIsRejectedWithoutRepeatingIt() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new IpWhoClient("sk.secret_part\nmore"));
        assertFalse(error.getMessage().contains("secret_part"));
        assertThrows(IllegalArgumentException.class, () -> new IpWhoClient("  \n"));
    }

    @Test
    void reportsJsonFailuresEvenWhenCsvOrXmlWasRequested() {
        reply(200, "{\"success\":false,\"error\":\"quota_exhausted\",\"message\":\"Daily quota reached\"}");
        IpWhoException csv = assertThrows(IpWhoException.class,
                () -> client.lookup("8.8.8.8", "csv", null));
        IpWhoException xml = assertThrows(IpWhoException.class, () -> client.me("xml", null));
        for (IpWhoException error : List.of(csv, xml)) {
            assertEquals(200, error.getStatusCode());
            assertTrue(error.getMessage().contains("quota_exhausted"));
            assertTrue(error.getMessage().contains("Daily quota reached"));
        }

        reply(200, "<response><success>true</success></response>");
        assertEquals("<response><success>true</success></response>",
                client.lookup("8.8.8.8", "xml", null).getData().getIp());
        reply(200, "data.ip,success\r\n8.8.8.8,true\r\n");
        assertEquals("data.ip,success\r\n8.8.8.8,true\r\n", client.me("csv", null).getData().getIp());
    }

    @Test
    void gatewayPathAndQuerySurviveEndpointAndOptionJoining() throws IOException {
        IpWhoClient gateway = clientFor(KEY, url + "/team%2Fedge/v1/?route=a%2Bb&route=b&flag&api%4Bey=" + KEY);
        gateway.lookup("2001:db8::1", "json", "geoLocation,timezone");
        gateway.me();
        reply(200, fixture("bulk"));
        gateway.bulk(List.of("8.8.8.8", "2001:db8::1", "8.8.8.8"));

        assertEquals(List.of(
                "/team%2Fedge/v1/ip/2001%3Adb8%3A%3A1?route=a%2Bb&route=b&flag&get=geoLocation%2Ctimezone",
                "/team%2Fedge/v1/me?route=a%2Bb&route=b&flag",
                "/team%2Fedge/v1/bulk/8.8.8.8,2001%3Adb8%3A%3A1,8.8.8.8?route=a%2Bb&route=b&flag"
        ), targets);
        assertEquals(List.of("Bearer " + KEY, "Bearer " + KEY, "Bearer " + KEY), authorizations);
    }

    @Test
    void preservesLegacyRowsAndDuplicateAddressesInResponseOrder() {
        reply(200, "{\"success\":true,\"data\":{\"responseArray\":["
                + "{\"success\":true,\"data\":{\"ip\":\"1.1.1.1\",\"currency\":null}},"
                + "{\"success\":false,\"ip\":\"8.8.8.8\",\"message\":\"quota\",\"error\":\"rate_limit_exceeded\"},"
                + "{\"success\":true,\"ip\":\"1.1.1.1\"}]}}");
        List<IpGeoResponse> rows = client.bulk(List.of("1.1.1.1", "1.1.1.1", "8.8.8.8"));
        assertEquals(List.of("1.1.1.1", "8.8.8.8", "1.1.1.1"),
                rows.stream().map(row -> row.getData().getIp()).collect(Collectors.toList()));
        assertNull(rows.get(0).getData().getCurrency());
        assertFalse(rows.get(1).isSuccess());
        assertEquals("quota", rows.get(1).getMessage());
        assertEquals("rate_limit_exceeded", rows.get(1).getError());
        assertNull(rows.get(0).getError());
    }

    @Test
    void reportApiFailureCodesForTypedLookupAndBulk() {
        reply(200, "{\"success\":false,\"error\":\"permission_denied\"}");
        assertEquals("permission_denied",
                assertThrows(IpWhoException.class, () -> client.lookup("8.8.8.8")).getMessage());
        assertEquals("permission_denied",
                assertThrows(IpWhoException.class, () -> client.bulk(List.of("8.8.8.8"))).getMessage());
    }

    @Test
    void rejectsMalformedAndNullJsonWithoutExposingCredentials() {
        for (String badBody : List.of("null", "{\"success\":true}junk", KEY)) {
            reply(200, badBody);
            IpWhoException single = assertThrows(IpWhoException.class, client::me);
            IpWhoException bulk = assertThrows(IpWhoException.class, () -> client.bulk(List.of("8.8.8.8")));
            for (IpWhoException error : List.of(single, bulk)) {
                assertFalse(error.toString().contains(KEY));
                assertFalse(String.valueOf(error.getCause()).contains(KEY));
            }
        }
    }

    @Test
    void redactsCredentialsEchoedByJsonAndPlainTextErrors() {
        reply(429, "{\"error\":\"rate_limit_exceeded\",\"message\":\"Rejected " + KEY + "\"}");
        RateLimitException error = assertThrows(RateLimitException.class, client::me);
        assertTrue(error.getMessage().contains("rate_limit_exceeded"));
        assertFalse(error.getMessage().contains(KEY));
        reply(503, "Gateway echoed " + KEY);
        assertFalse(assertThrows(IpWhoException.class, client::me).getMessage().contains(KEY));
    }

    @Test
    void timeoutCoversAnIncompleteResponseBody() {
        server.createContext("/slow/me", exchange -> {
            byte[] bytes = "{\"success\":true,\"data\":{}}".getBytes(StandardCharsets.UTF_8);
            try {
                exchange.sendResponseHeaders(200, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes, 0, 1);
                    out.flush();
                    Thread.sleep(1500);
                    out.write(bytes, 1, bytes.length - 1);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        IpWhoClient shortTimeout = new IpWhoClient(KEY, url + "/slow",
                HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build(), Duration.ofMillis(400));
        IpWhoException error = assertThrows(IpWhoException.class, shortTimeout::me);
        assertTrue(error.getCause() instanceof java.net.http.HttpTimeoutException);
    }

    @Test
    void interruptionRestoresTheCallingThreadsInterruptFlag() throws Exception {
        CountDownLatch requestArrived = new CountDownLatch(1);
        CountDownLatch releaseHandler = new CountDownLatch(1);
        server.createContext("/wait/me", exchange -> {
            requestArrived.countDown();
            try {
                releaseHandler.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        IpWhoClient waiting = clientFor(KEY, url + "/wait");
        FutureTask<Boolean> call = new FutureTask<>(() -> {
            IpWhoException error = assertThrows(IpWhoException.class, waiting::me);
            assertTrue(error.getCause() instanceof InterruptedException);
            return Thread.currentThread().isInterrupted();
        });
        Thread thread = new Thread(call, "ipwho-interruption-test");
        thread.setDaemon(true);
        thread.start();
        try {
            assertTrue(requestArrived.await(5, TimeUnit.SECONDS));
            thread.interrupt();
            assertTrue(call.get(2, TimeUnit.SECONDS));
        } finally {
            releaseHandler.countDown();
        }
    }
}
