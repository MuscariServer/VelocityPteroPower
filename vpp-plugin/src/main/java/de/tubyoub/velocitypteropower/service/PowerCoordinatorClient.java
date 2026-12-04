package de.tubyoub.velocitypteropower.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.io.InputStream;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.SocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** Experimental blocking transport. Invoke only on a dedicated worker. */
public final class PowerCoordinatorClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final URI base;
    private final String secret;
    private final HttpClient client;

    public PowerCoordinatorClient(URI base, String secret) {
        if (base == null || !("http".equals(base.getScheme()) || "https".equals(base.getScheme()))
                || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null
                || !(base.getPath().isEmpty() || "/".equals(base.getPath()))) {
            throw new IllegalArgumentException("Invalid coordinator URI");
        }
        if (secret == null || secret.length() < 32
                || !secret.chars().allMatch(c -> c >= 33 && c <= 126)) {
            throw new IllegalArgumentException("Invalid coordinator secret");
        }
        this.base = base;
        this.secret = secret;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER)
                .proxy(new ProxySelector() {
                    @Override
                    public List<Proxy> select(URI uri) {
                        return List.of(Proxy.NO_PROXY);
                    }

                    @Override
                    public void connectFailed(URI uri, SocketAddress address, IOException error) {
                        // No proxy is used.
                    }
                })
                .build();
    }

    public Optional<String> acquireAdmission(UUID server, UUID requestId)
            throws IOException, InterruptedException {
        JsonNode result = post("/v1/admission/acquire", Map.of(
                "server_uuid", server.toString(), "request_id", requestId.toString()));
        JsonNode token = result.get("token");
        if (token != null && token.isNull()) {
            return Optional.empty();
        }
        if (token == null || !token.isTextual() || !token.asText().matches("[0-9a-f]{32}")) {
            throw new IOException("Invalid coordinator token");
        }
        return Optional.of(token.asText());
    }

    public boolean releaseAdmission(UUID server, UUID requestId, String token)
            throws IOException, InterruptedException {
        if (token == null || !token.matches("[0-9a-f]{32}")) {
            throw new IllegalArgumentException("Invalid reservation token");
        }
        JsonNode result = post("/v1/admission/release", Map.of(
                "server_uuid", server.toString(), "request_id", requestId.toString(), "token", token));
        JsonNode released = result.get("released");
        if (released == null || !released.isBoolean()) {
            throw new IOException("Invalid coordinator release response");
        }
        return released.booleanValue();
    }

    private JsonNode post(String path, Map<String, String> fields)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(base.resolve(path))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + secret)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(fields)))
                .build();
        HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200
                    || !response.headers().firstValue("Content-Type").orElse("")
                            .split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
                throw new IOException("Unexpected coordinator response");
            }
            byte[] bytes = body.readNBytes(4097);
            if (bytes.length > 4096) {
                throw new IOException("Coordinator response too large");
            }
            JsonNode result = JSON.readTree(bytes);
            if (result == null || !result.isObject()) {
                throw new IOException("Invalid coordinator response");
            }
            return result;
        }
    }
}
