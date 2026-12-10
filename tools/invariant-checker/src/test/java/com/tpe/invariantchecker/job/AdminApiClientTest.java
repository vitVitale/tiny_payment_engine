package com.tpe.invariantchecker.job;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Modifier;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/** The admin-API client of specs/26-observability.md §12: GET only, with the {@code ops:read} token once there is one. */
class AdminApiClientTest {

    private record Request(String method, String path, String authorization) {}

    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private URI baseUrl;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestHeaders().getFirst("Authorization")));
            byte[] body = "{\"status\":\"OPEN\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        baseUrl = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void readsAServiceWithTheTokenOfTheInvariantCheckerClient() {
        var client = new AdminApiClient(RestClient.builder(), Map.of("csm-gateway", baseUrl),
                () -> Optional.of("ops-read-token"));

        String body = client.get("csm-gateway", "/v1/transactions/{txId}", String.class, "TX1");

        assertThat(body).contains("OPEN");
        assertThat(requests).containsExactly(new Request("GET", "/v1/transactions/TX1", "Bearer ops-read-token"));
    }

    @Test
    void withoutATokenYetItSendsNoAuthorization() {
        var client = new AdminApiClient(RestClient.builder(), Map.of("payment-orchestrator", baseUrl),
                AdminApiClient.AccessToken.NONE);

        client.get("payment-orchestrator", "/v1/cases", String.class);

        assertThat(requests).containsExactly(new Request("GET", "/v1/cases", null));
    }

    @Test
    void aServiceWithoutAConfiguredAdminApiIsRefused() {
        var client = new AdminApiClient(RestClient.builder(), Map.of(), AdminApiClient.AccessToken.NONE);

        assertThatIllegalArgumentException().isThrownBy(() -> client.get("ledger-service", "/v1/accounts",
                String.class));
    }

    @Test
    void itHasNoMethodThatCouldCallAMutatingEndpoint() {
        assertThat(Arrays.stream(AdminApiClient.class.getDeclaredMethods())
                .filter(method -> Modifier.isPublic(method.getModifiers())).map(java.lang.reflect.Method::getName))
                .containsExactly("get");
    }
}
