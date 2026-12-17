package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.PROJECT;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.SITE;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

final class PilotWmsClient {
    private static final Duration DEADLINE = Duration.ofSeconds(2);
    private static final int MAX_BODY_BYTES = 64 * 1024;
    private final URI origin;
    private final String token;
    private final ObjectMapper mapper;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(DEADLINE)
            .proxy(ProxySelector.of(null)).followRedirects(HttpClient.Redirect.NEVER).build();

    PilotWmsClient(URI origin, String token, ObjectMapper mapper) {
        this.origin = origin;
        this.token = token;
        this.mapper = mapper;
    }

    boolean configured() {
        return origin != null;
    }

    Reading steel(String taskId, String span, String location, String direction, String trace) {
        return read("steel-location-status", Map.of("task_id", taskId, "span_code", span,
                "location_code", location, "direction", direction), trace);
    }

    Reading silo(String taskId, String silo, String direction, String vehicle, String trip, String trace) {
        var params = new LinkedHashMap<>(Map.of("task_id", taskId, "silo_id", silo, "direction", direction));
        if (vehicle != null) params.put("vehicle_id", vehicle);
        if (trip != null) params.put("vehicle_trip_id", trip);
        return read("silo-metering", params, trace);
    }

    private Reading read(String endpoint, Map<String, String> params, String trace) {
        if (!configured()) return new Reading(null, "WMS_NOT_CONFIGURED");
        var query = new LinkedHashMap<>(params);
        query.put("project_id", PROJECT);
        query.put("site_id", SITE);
        String encoded = query.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
        HttpRequest request = HttpRequest.newBuilder(origin.resolve("/api/v1/wms/" + endpoint + "?" + encoded))
                .timeout(DEADLINE).header("Accept", "application/json").header("Authorization", "Bearer " + token)
                .header("X-Trace-Id", trace == null ? UUID.randomUUID().toString() : trace).GET().build();
        // The deadline covers the body as well as the response headers.
        var responseFuture = http.sendAsync(request, info -> info.statusCode() == 200
                ? new LimitedBody() : HttpResponse.BodySubscribers.replacing(new byte[0]));
        try {
            HttpResponse<byte[]> response = responseFuture.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
            if (response.statusCode() != 200) return new Reading(null, "WMS_HTTP_ERROR");
            JsonNode body = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(response.body());
            if (body == null || !body.isObject()) return new Reading(null, "WMS_INVALID_RESPONSE");
            if (!query.entrySet().stream().allMatch(entry -> entry.getValue().equals(body.path(entry.getKey()).textValue()))) {
                return new Reading(null, "WMS_SCOPE_MISMATCH");
            }
            return new Reading(body, null);
        } catch (TimeoutException e) {
            responseFuture.cancel(true);
            return new Reading(null, "WMS_QUERY_TIMEOUT");
        } catch (InterruptedException e) {
            responseFuture.cancel(true);
            Thread.currentThread().interrupt();
            return new Reading(null, "WMS_UNAVAILABLE");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String reason = cause instanceof HttpTimeoutException ? "WMS_QUERY_TIMEOUT"
                    : cause instanceof ResponseTooLarge ? "WMS_INVALID_RESPONSE" : "WMS_UNAVAILABLE";
            return new Reading(null, reason);
        } catch (IOException e) {
            return new Reading(null, "WMS_INVALID_RESPONSE");
        }
    }

    record Reading(JsonNode body, String error) {}

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long size;

        @Override
        public CompletionStage<byte[]> getBody() { return delegate.getBody(); }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> value) {
            size += value.stream().mapToLong(ByteBuffer::remaining).sum();
            if (size > MAX_BODY_BYTES) {
                delegate.onError(new ResponseTooLarge());
                subscription.cancel();
                return;
            }
            delegate.onNext(value);
        }

        @Override
        public void onError(Throwable error) { delegate.onError(error); }

        @Override
        public void onComplete() { delegate.onComplete(); }
    }

    private static final class ResponseTooLarge extends IOException {}
}
