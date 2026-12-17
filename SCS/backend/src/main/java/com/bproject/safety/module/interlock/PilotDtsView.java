package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PsmsPilotProtocol.DTS;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.PROFILE;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.SITE;

import com.bproject.safety.common.error.ApiException;
import com.bproject.safety.config.JwtVerifier;
import com.bproject.safety.module.alert.model.DemoAlert;
import com.bproject.safety.module.alert.repository.AlertRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@Profile(PROFILE)
class PilotDtsView implements WebSocketConfigurer {
    private static final String COORDINATES = PilotCad.VERSION;
    private final PsmsPilotStore store;
    private final AlertRepository alerts;
    private final PilotFenceAlerts fenceAlerts;
    private final JwtVerifier verifier;
    private final ObjectMapper mapper;
    private final URI webOrigin;
    private final PilotCad cad;
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();
    private final Map<String, String> acknowledged = new ConcurrentHashMap<>();

    PilotDtsView(PsmsPilotStore store, AlertRepository alerts, PilotFenceAlerts fenceAlerts,
                 JwtVerifier psmsPilotJwt, ObjectMapper mapper, PilotCad cad,
                 @Value("${app.interlock.psms-simulation.dts-web-origin:http://127.0.0.1:5173}") URI webOrigin) {
        this.store = store;
        this.alerts = alerts;
        this.fenceAlerts = fenceAlerts;
        this.verifier = psmsPilotJwt;
        this.mapper = mapper;
        this.webOrigin = PsmsPilotConfiguration.loopbackOrigin(webOrigin);
        this.cad = cad;
    }

    @GetMapping("/api/v1/safety/dts/alerts")
    ObjectNode snapshot(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                        @RequestParam("project_id") String project, @RequestParam("region_id") String region,
                        @RequestParam("site_id") String site, @RequestParam("coordinate_version") String coordinates) {
        authorize(auth, project, region, site, coordinates);
        return envelope().set("alerts", mapper.valueToTree(events()));
    }

    @GetMapping("/api/v1/safety/dts/overlay")
    ObjectNode overlay(@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String auth,
                       @RequestParam("project_id") String project, @RequestParam("region_id") String region,
                       @RequestParam("site_id") String site, @RequestParam("coordinate_version") String coordinates) {
        authorize(auth, project, region, site, coordinates);
        ObjectNode result = store.transaction(() -> {
            var overlay = envelope();
            overlay.set("fences", mapper.valueToTree(geometry("FENCE")));
            overlay.set("cameras", mapper.valueToTree(geometry("CAMERA")));
            return overlay;
        });
        var pairs = result.putArray("anti_collision_pairs");
        List<DemoAlert> currentAlerts = alerts.findAll();
        for (JsonNode item : cad.pairs) {
            ObjectNode pair = item.deepCopy();
            var latest = currentAlerts.stream().filter(alert -> "COLLISION".equals(alert.decisionSourceType)
                            && item.path("pair_id").asText().equals(alert.decisionSourceCode))
                    .findFirst();
            pair.put("state", latest.map(alert -> alert.statusCode).orElse("UNKNOWN"));
            pair.put("severity", latest.map(alert -> alert.riskCode).orElse(null));
            latest.ifPresent(alert -> pair.put("event_id", alert.id));
            pairs.add(pair);
        }
        return result;
    }

    private List<JsonNode> geometry(String kind) {
        return store.db.query("""
                SELECT geometry_json FROM spatial_object WHERE site_id = ? AND geometry_version = ? AND object_type = ?
                ORDER BY object_code
                """, (rs, row) -> store.node(rs.getString(1)), SITE, COORDINATES, kind);
    }

    private List<ObjectNode> events() {
        return alerts.findAll().stream().map(this::event).toList();
    }

    ObjectNode event(DemoAlert alert) {
        String type = switch (alert.decisionSourceType == null ? "" : alert.decisionSourceType) {
            case "FENCE" -> "FENCE_TRIGGERED";
            case "COLLISION" -> "ANTI_COLLISION_LEVEL_CHANGED";
            default -> "SAFETY_ALERT";
        };
        ObjectNode event = envelope().put("event_id", alert.id).put("event_type", type).put("title", alert.title)
                .put("severity", alert.riskCode).put("status", alert.statusCode).put("asset_id", alert.target)
                .put("object_id", alert.decisionSourceCode).putNull("task_id").putNull("pose");
        if (alert.occurredAt != null) event.put("ts_event", PsmsPermitService.time(alert.occurredAt.toInstant()));
        if (alert.updatedAt != null) event.put("updated_at", PsmsPermitService.time(alert.updatedAt.toInstant()));
        if (type.equals("ANTI_COLLISION_LEVEL_CHANGED")) {
            JsonNode pair = cad.pair(alert.decisionSourceCode);
            if (!pair.isMissingNode()) {
                event.put("pair_id", pair.path("pair_id").asText());
                JsonNode anchor = cad.device(pair.path("device_a").asText());
                if (!anchor.isMissingNode()) {
                    event.put("zone_id", anchor.path("zone_code").asText());
                    ObjectNode pose = anchor.path("pose").deepCopy();
                    event.set("pose", pose.put("source", "CAD_DEVICE_ANCHOR"));
                }
            }
        }
        var cameraRefs = event.putArray("camera_refs");
        for (JsonNode fence : cad.anchors.path("fences")) {
            if (!fence.path("fence_id").asText().equals(alert.decisionSourceCode)) continue;
            String zone = fence.path("zone_code").asText();
            event.put("zone_id", zone);
            var vertices = fence.path("polygon_local_m");
            if (!vertices.isEmpty()) {
                double x = 0;
                double y = 0;
                for (JsonNode vertex : vertices) {
                    x += vertex.path("x_m").asDouble();
                    y += vertex.path("y_m").asDouble();
                }
                event.putObject("pose").put("x_m", x / vertices.size()).put("y_m", y / vertices.size())
                        .put("z_m", fence.path("base_z_m").asDouble()).put("source", "CAD_FENCE_ANCHOR");
            }
        }
        String zone = event.path("zone_id").textValue();
        if (zone != null) {
            for (JsonNode camera : cad.anchors.path("cameras")) {
                if (zone.equals(camera.path("zone_code").asText())) cameraRefs.add(camera.path("camera_id").asText());
            }
        }
        var link = UriComponentsBuilder.fromUri(webOrigin).path("/safety/alerts")
                .queryParam("eventId", "{id}").queryParam("source", "dts");
        JsonNode withdrawal = fenceAlerts.withdrawal(alert.dedupKey);
        if (withdrawal != null) {
            String taskId = withdrawal.path("task_id").asText();
            String traceId = withdrawal.path("trace_id").asText();
            event.put("task_id", taskId).put("task_revision", withdrawal.path("task_revision").asInt())
                    .put("permit_id", withdrawal.path("permit_id").asText()).put("trace_id", traceId);
            event.put("detail_deep_link", link.queryParam("taskId", "{task}").queryParam("traceId", "{trace}")
                    .encode().buildAndExpand(alert.id, taskId, traceId).toUriString());
        } else {
            event.put("detail_deep_link", link.encode().buildAndExpand(alert.id).toUriString());
        }
        event.put("event_version", PsmsPilotStore.hash(event.toString()));
        return event;
    }

    private static ObjectNode envelope() {
        ObjectNode scope = PsmsPermitService.scope();
        scope.remove("zone_id");
        return scope.put("coordinate_version", COORDINATES);
    }

    private JsonNode authorize(String auth, String project, String region, String site, String coordinates) {
        JsonNode claims = PsmsPilotController.authorize(verifier, auth, DTS);
        PsmsPilotController.verifyScope(project, region, site, null);
        if (!COORDINATES.equals(coordinates)) throw ApiException.badRequest("坐标版本不匹配");
        return claims;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(new DtsSocket(), "/ws/v1/safety/dts-events").addInterceptors(new DtsHandshake());
    }

    @Scheduled(fixedDelay = 750)
    public void dispatch() {
        if (connections.isEmpty()) return;
        List<ObjectNode> pending = events();
        for (Connection connection : connections.values()) {
            try {
                if (!Instant.now().isBefore(connection.expiresAt())) {
                    connection.session().close(CloseStatus.POLICY_VIOLATION);
                    continue;
                }
                for (ObjectNode event : pending) {
                    String id = event.path("event_id").asText();
                    String version = event.path("event_version").asText();
                    if (version.equals(acknowledged.get(id)) || version.equals(connection.delivered().get(id))) continue;
                    connection.delivered().put(id, version);
                    connection.session().sendMessage(new TextMessage(event.toString()));
                }
            } catch (IOException | IllegalStateException e) {
                connections.remove(connection.session().getId(), connection);
            }
        }
    }

    private final class DtsSocket extends TextWebSocketHandler {
        @Override
        public void afterConnectionEstablished(WebSocketSession session) {
            connections.put(session.getId(), new Connection(new ConcurrentWebSocketSessionDecorator(session, 2_000, 64_000),
                    (Instant) session.getAttributes().get("expires_at"), new ConcurrentHashMap<>()));
        }

        @Override
        protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
            Connection connection = connections.get(session.getId());
            if (connection == null) return;
            JsonNode ack = mapper.readTree(message.getPayload());
            if (ack == null || !"ACK".equals(ack.path("type").asText()) || !Instant.now().isBefore(connection.expiresAt())) return;
            String id = ack.path("event_id").asText();
            String version = ack.path("event_version").asText();
            if (version.equals(connection.delivered().get(id))) acknowledged.put(id, version);
        }

        @Override
        public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
            connections.remove(session.getId());
        }
    }

    private final class DtsHandshake implements HandshakeInterceptor {
        @Override
        public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler,
                                       Map<String, Object> attributes) {
            var query = UriComponentsBuilder.fromUri(request.getURI()).build().getQueryParams();
            try {
                JsonNode claims = authorize(request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION), query.getFirst("project_id"),
                        query.getFirst("region_id"), query.getFirst("site_id"), query.getFirst("coordinate_version"));
                if (!claims.path("exp").canConvertToLong()) {
                    response.setStatusCode(HttpStatus.UNAUTHORIZED);
                    return false;
                }
                attributes.put("expires_at", Instant.ofEpochSecond(claims.path("exp").asLong()));
                return true;
            } catch (ApiException ex) {
                response.setStatusCode(ex.status());
                return false;
            }
        }

        @Override
        public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response, WebSocketHandler handler, Exception ex) {
        }
    }

    private record Connection(WebSocketSession session, Instant expiresAt, Map<String, String> delivered) {}
}
