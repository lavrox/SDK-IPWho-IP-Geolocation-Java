package com.ipwho;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.StringJoiner;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

public class IpWhoClient {
    private static final String DEFAULT_BASE_URL = "https://api.ipwho.org";
    private static final String VERSION = "2.0.0";
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final String apiKey;
    private final URI baseUri;
    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final ObjectMapper objectMapper;

    /**
     * Creates a new IPWho API client.
     *
     * @param apiKey Your IPWho API key (required).
     */
    public IpWhoClient(String apiKey) {
        this(apiKey, DEFAULT_BASE_URL, HttpClient.newBuilder()
                .connectTimeout(DEFAULT_TIMEOUT)
                .build());
    }

    /**
     * Creates a new IPWho API client with custom base URL and HTTP client.
     * Each request times out after 30 seconds.
     *
     * @param apiKey     Your IPWho API key.
     * @param baseUrl    Override the API base URL.
     * @param httpClient Custom {@link HttpClient}, for example to use a proxy.
     */
    public IpWhoClient(String apiKey, String baseUrl, HttpClient httpClient) {
        this(apiKey, baseUrl, httpClient, DEFAULT_TIMEOUT);
    }

    /**
     * Creates a new IPWho API client with a custom request timeout.
     *
     * @param apiKey         Your IPWho API key.
     * @param baseUrl        Override the API base URL.
     * @param httpClient     Custom {@link HttpClient}.
     * @param requestTimeout How long to wait for each complete response.
     */
    public IpWhoClient(String apiKey, String baseUrl, HttpClient httpClient, Duration requestTimeout) {
        String key = apiKey == null ? "" : apiKey.strip();
        if (key.isEmpty()) {
            throw new IllegalArgumentException("apiKey is required");
        }
        // The key is sent in a header. Reject it here, without repeating it,
        // rather than let the HTTP client quote it in an error message.
        if (!key.chars().allMatch(c -> c >= ' ' && c <= '~')) {
            throw new IllegalArgumentException("apiKey contains characters that are not allowed");
        }
        this.apiKey = key;
        try {
            this.baseUri = URI.create(baseUrl);
        } catch (IllegalArgumentException | NullPointerException e) {
            throw new IllegalArgumentException("baseUrl must be an HTTP or HTTPS URL");
        }
        if (baseUri.getHost() == null || baseUri.getRawUserInfo() != null ||
                !("http".equalsIgnoreCase(baseUri.getScheme()) || "https".equalsIgnoreCase(baseUri.getScheme()))) {
            throw new IllegalArgumentException("baseUrl must be an HTTP or HTTPS URL without user information");
        }
        this.httpClient = httpClient;
        this.requestTimeout = requestTimeout;
        this.objectMapper = new ObjectMapper()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    // ── Public API ──────────────────────────────────────────────────

    /**
     * Look up geolocation for a specific IP address.
     *
     * @param ip     The IPv4 or IPv6 address.
     * @param format Response format: "json" (default), "xml", "csv".
     * @param fields Comma-separated list of fields to include, or null for all.
     * @return IpGeoResponse with the lookup result.
     * @throws IpWhoException on API or transport errors.
     */
    public IpGeoResponse lookup(String ip, String format, String fields) {
        return execute(buildUri("/ip/" + encode(ip), format, fields), format);
    }

    /**
     * Look up geolocation for a specific IP address (JSON, all fields).
     */
    public IpGeoResponse lookup(String ip) {
        return lookup(ip, null, null);
    }

    /**
     * Look up geolocation for the caller's own IP address.
     *
     * @param format Response format (see {@link #lookup(String, String, String)}).
     * @param fields Fields filter.
     * @return IpGeoResponse with the caller's geolocation.
     */
    public IpGeoResponse me(String format, String fields) {
        return execute(buildUri("/me", format, fields), format);
    }

    /**
     * Look up geolocation for the caller's own IP address (JSON, all fields).
     */
    public IpGeoResponse me() {
        return me(null, null);
    }

    /**
     * Perform geolocation lookups for multiple IP addresses.
     *
     * @param ips List of IPv4 or IPv6 addresses.
     * @return List of IpGeoResponse, in the order returned by the API. Check each row's
     *         {@code isSuccess()}. A failed row can carry an IP, a message and an API error code.
     * @throws IpWhoException on API or transport errors.
     */
    public List<IpGeoResponse> bulk(List<String> ips) {
        if (ips == null || ips.isEmpty()) {
            throw new IllegalArgumentException("ips must not be empty");
        }
        String bulkParam = ips.stream().map(IpWhoClient::encode).collect(Collectors.joining(","));
        return executeBulk(buildUri("/bulk/" + bulkParam, null, null));
    }

    // ── Internal ────────────────────────────────────────────────────

    /** The API key is not part of the URL: {@link #send} puts it in a header. */
    private URI buildUri(String path, String format, String fields) {
        StringJoiner query = new StringJoiner("&");
        String baseQuery = baseUri.getRawQuery();
        if (baseQuery != null && !baseQuery.isEmpty()) {
            for (String parameter : baseQuery.split("&", -1)) {
                String name = parameter.split("=", 2)[0];
                if (!"apiKey".equalsIgnoreCase(URLDecoder.decode(name, StandardCharsets.UTF_8))) {
                    query.add(parameter);
                }
            }
        }
        if (isRawFormat(format)) {
            query.add("format=" + encode(format));
        }
        if (fields != null && !fields.isEmpty()) {
            query.add("get=" + encode(fields));
        }
        String target = baseUri.getScheme() + "://" + baseUri.getRawAuthority()
                + baseUri.getRawPath().replaceFirst("/$", "") + path;
        return URI.create(query.length() == 0 ? target : target + "?" + query);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static boolean isRawFormat(String format) {
        return format != null && !format.isEmpty() && !"json".equalsIgnoreCase(format);
    }

    private HttpResponse<String> send(URI uri) {
        HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("Authorization", "Bearer " + apiKey)
                .header("User-Agent", "ipwho-java-sdk/" + VERSION)
                .GET()
                .build();
        CompletableFuture<HttpResponse<String>> exchange =
                httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        try {
            // HttpRequest.timeout can expire once the headers arrive on older JDKs.
            // Also bound the wait for the complete body.
            long nanos = requestTimeout.compareTo(Duration.ofNanos(Long.MAX_VALUE)) >= 0
                    ? Long.MAX_VALUE : requestTimeout.toNanos();
            return exchange.get(nanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            exchange.cancel(true);
            throw new IpWhoException("Request timed out", new HttpTimeoutException("Request timed out"));
        } catch (InterruptedException e) {
            exchange.cancel(true);
            Thread.currentThread().interrupt();
            throw new IpWhoException("Request interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            StringWriter trace = new StringWriter();
            cause.printStackTrace(new PrintWriter(trace));
            if (!trace.toString().equals(redact(trace.toString()))) {
                throw new IpWhoException("Request failed");
            }
            throw new IpWhoException("Request failed: " + cause.getMessage(), cause);
        }
    }

    private IpGeoResponse execute(URI uri, String format) {
        HttpResponse<String> response = send(uri);
        int status = response.statusCode();
        String body = response.body();
        if (status != 200) {
            throw httpFailure(status, body);
        }

        if (isRawFormat(format)) {
            // Some gateways return an API failure envelope even when CSV or XML was requested.
            JsonNode envelope = body.stripLeading().startsWith("{") ? tryReadJson(body) : null;
            if (envelope != null && (envelope.path("success").isBoolean() && !envelope.path("success").asBoolean()
                    || !envelope.has("success") && text(envelope, "error") != null)) {
                throw apiFailure(status, envelope, "API returned success=false");
            }
            IpGeoResponse result = new IpGeoResponse();
            result.setSuccess(true);
            IpGeoResponse.GeoData data = new IpGeoResponse.GeoData();
            data.setIp(body);
            result.setData(data);
            return result;
        }

        return readSuccess(body, IpGeoResponse.class, "API returned success=false");
    }

    private List<IpGeoResponse> executeBulk(URI uri) {
        HttpResponse<String> response = send(uri);
        if (response.statusCode() != 200) {
            throw httpFailure(response.statusCode(), response.body());
        }

        BulkResponse bulk = readSuccess(response.body(), BulkResponse.class, "API returned success=false for bulk request");
        if (bulk.getData() == null || bulk.getData().getResponseArray() == null) {
            throw new IpWhoException(200, "Bulk response data is null");
        }
        List<IpGeoResponse> rows = bulk.getData().getResponseArray();
        for (IpGeoResponse row : rows) {
            if (row == null) {
                throw new IpWhoException(200, "Bulk response contains a null row");
            }
            if (!row.isSuccess()) {
                row.setMessage(redact(row.getMessage()));
                row.setError(redact(row.getError()));
            }
        }
        return rows;
    }

    private <T> T readSuccess(String body, Class<T> type, String fallback) {
        JsonNode envelope = tryReadJson(body);
        if (envelope == null || !envelope.isObject()) {
            throw new IpWhoException(200, "Invalid JSON response");
        }
        if (!envelope.path("success").asBoolean(false)) {
            throw apiFailure(200, envelope, fallback);
        }
        try {
            return objectMapper.treeToValue(envelope, type);
        } catch (IOException e) {
            // Parser errors can include arbitrary response text, including an echoed credential.
            throw new IpWhoException(200, "Invalid JSON response");
        }
    }

    private JsonNode tryReadJson(String body) {
        try {
            return objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
        } catch (IOException e) {
            return null;
        }
    }

    private IpWhoException httpFailure(int status, String body) {
        JsonNode envelope = tryReadJson(body);
        String fallback = envelope == null && !body.isBlank() ? body : "HTTP " + status;
        return apiFailure(status, envelope, fallback);
    }

    private IpWhoException apiFailure(int status, JsonNode envelope, String fallback) {
        String message = text(envelope, "message");
        String code = text(envelope, "error");
        if (message == null) {
            message = code == null ? fallback : code;
        } else if (code != null && !message.equals(code)) {
            message += " (" + code + ")";
        }
        message = redact(message);
        switch (status) {
            case 404: return new NotFoundException(status, message);
            case 429: return new RateLimitException(status, message);
            default: return new IpWhoException(status, message);
        }
    }

    private static String text(JsonNode envelope, String field) {
        JsonNode value = envelope == null ? null : envelope.get(field);
        return value != null && value.isTextual() && !value.textValue().isBlank() ? value.textValue() : null;
    }

    private String redact(String text) {
        if (text == null) {
            return null;
        }
        return text.replace(apiKey, "[redacted]")
                .replace(encode(apiKey), "[redacted]")
                .replace(URLEncoder.encode(apiKey, StandardCharsets.UTF_8), "[redacted]");
    }
}
