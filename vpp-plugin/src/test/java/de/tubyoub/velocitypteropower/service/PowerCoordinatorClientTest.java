package de.tubyoub.velocitypteropower.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class PowerCoordinatorClientTest {
    private static final String SECRET = "a".repeat(32);
    private static final String TOKEN = "b".repeat(32);
    private final UUID serverId = UUID.randomUUID();
    private final UUID requestId = UUID.randomUUID();
    private final AtomicReference<String> body = new AtomicReference<>();
    private final AtomicReference<String> auth = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<String> method = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile String response = "{\"token\":\"" + TOKEN + "\"}";
    private volatile String contentType = "application/json";
    private volatile int status = 200;
    private HttpServer server;
    private URI uri;
    private PowerCoordinatorClient client;

    @BeforeEach void setup() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try {
                calls.incrementAndGet();
                path.set(exchange.getRequestURI().getPath());
                method.set(exchange.getRequestMethod());
                auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", contentType);
                if (status == 307) {
                    exchange.getResponseHeaders().set("Location", "/redirected");
                }
                byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
        server.start();
        uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new PowerCoordinatorClient(uri, SECRET);
    }

    @AfterEach void cleanup() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test void acquireSendsAuthenticatedRequest() throws Exception {
        assertEquals(TOKEN, client.acquireAdmission(serverId, requestId).orElseThrow());
        assertEquals("/v1/admission/acquire", path.get());
        assertEquals("POST", method.get());
        assertEquals("Bearer " + SECRET, auth.get());
        var json = new ObjectMapper().readTree(body.get());
        assertEquals(serverId.toString(), json.get("server_uuid").asText());
        assertEquals(requestId.toString(), json.get("request_id").asText());
        assertEquals(1, calls.get());
    }

    @Test void deniedAdmissionReturnsEmpty() throws Exception {
        response = "{\"token\":null}";
        assertTrue(client.acquireAdmission(serverId, requestId).isEmpty());
    }

    @Test void releaseSendsMatchingToken() throws Exception {
        response = "{\"released\":true}";
        assertTrue(client.releaseAdmission(serverId, requestId, TOKEN));
        assertEquals("/v1/admission/release", path.get());
        var json = new ObjectMapper().readTree(body.get());
        assertEquals(TOKEN, json.get("token").asText());
        assertEquals(serverId.toString(), json.get("server_uuid").asText());
        assertEquals(requestId.toString(), json.get("request_id").asText());
        response = "{\"released\":false}";
        assertFalse(client.releaseAdmission(serverId, requestId, TOKEN));
    }

    @Test void invalidTokensAreRejected() {
        for (String invalid : new String[]{"{}", "{\"token\":true}", "{\"token\":\"short\"}",
                "{\"token\":\"" + "z".repeat(32) + "\"}"}) {
            response = invalid;
            assertThrows(IOException.class, () -> client.acquireAdmission(serverId, requestId));
        }
    }

    @Test void invalidReleaseIsRejected() {
        response = "{\"released\":1}";
        assertThrows(IOException.class, () -> client.releaseAdmission(serverId, requestId, TOKEN));
        assertThrows(IllegalArgumentException.class,
                () -> client.releaseAdmission(serverId, requestId, "invalid"));
        assertEquals(1, calls.get());
    }

    @Test void malformedAndOversizedResponsesAreRejected() {
        for (String invalid : new String[]{"{", "[]", "x".repeat(4097)}) {
            response = invalid;
            assertThrows(IOException.class, () -> client.acquireAdmission(serverId, requestId));
        }
        response = "{\"token\":null}";
        contentType = "text/plain";
        assertThrows(IOException.class, () -> client.acquireAdmission(serverId, requestId));
    }

    @Test void unauthorizedResponseFails() {
        status = 401;
        assertThrows(IOException.class, () -> client.acquireAdmission(serverId, requestId));
        assertEquals(1, calls.get());
    }

    @Test void redirectsAreNotFollowed() {
        status = 307;
        assertThrows(IOException.class, () -> client.acquireAdmission(serverId, requestId));
        assertEquals(1, calls.get());
        assertEquals("/v1/admission/acquire", path.get());
    }

    @Test void invalidConfigurationIsRejected() {
        for (String invalid : new String[]{"ftp://localhost", "http://user:pass@localhost",
                "http://localhost/path", "http://localhost?x=1"}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new PowerCoordinatorClient(URI.create(invalid), SECRET));
        }
        assertThrows(IllegalArgumentException.class, () -> new PowerCoordinatorClient(uri, "short"));
    }
}
