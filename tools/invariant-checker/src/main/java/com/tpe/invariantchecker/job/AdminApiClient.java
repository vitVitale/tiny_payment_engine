package com.tpe.invariantchecker.job;

import java.net.URI;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import org.springframework.web.client.RestClient;

/**
 * Reads the services' admin APIs (specs/26-observability.md §12) as the client {@code tpe-invariant-checker} with
 * scope {@code ops:read} (ADR-012). It can only {@code GET}: the job never calls a mutating endpoint. The checks read
 * SQL today; this is where a check that needs a service's view goes.
 */
public final class AdminApiClient {

    /** The bearer token of {@code tpe-invariant-checker}, once the internal-auth client exists; empty until then. */
    @FunctionalInterface
    public interface AccessToken {

        Optional<String> current();

        AccessToken NONE = Optional::empty;
    }

    private final Map<String, RestClient> services;
    private final AccessToken token;

    public AdminApiClient(RestClient.Builder builder, Map<String, URI> baseUrls, AccessToken token) {
        this.services = baseUrls.entrySet().stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey,
                service -> builder.clone().baseUrl(service.getValue().toString()).build()));
        this.token = token;
    }

    /**
     * {@code GET} of {@code path} on {@code service}'s admin API.
     *
     * @param service as configured under {@code tpe.invariant-checker.admin}, e.g. {@code csm-gateway}
     * @param path e.g. {@code /v1/transactions/{txId}}, expanded with {@code variables}
     */
    public <T> T get(String service, String path, Class<T> type, Object... variables) {
        RestClient client = services.get(service);
        if (client == null) {
            throw new IllegalArgumentException("no admin API configured for " + service + ", only "
                    + services.keySet());
        }
        return client.get().uri(path, variables)
                .headers(headers -> token.current().ifPresent(headers::setBearerAuth))
                .retrieve().body(type);
    }
}
