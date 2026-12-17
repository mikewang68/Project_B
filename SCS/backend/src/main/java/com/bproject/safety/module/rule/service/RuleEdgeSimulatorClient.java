package com.bproject.safety.module.rule.service;

import com.bproject.safety.module.rule.model.DemoRule;
import com.bproject.safety.module.rule.model.DemoRule.EdgeNode;
import com.bproject.safety.module.rule.model.DemoRule.Param;
import com.bproject.safety.module.rule.model.RuleStatuses;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Sends rule configuration to the explicitly enabled, loopback-only simulator. */
@Component
@Profile("!server")
class RuleEdgeSimulatorClient {
    private static final Duration DEADLINE = Duration.ofSeconds(1);
    private static final String UNKNOWN_VERSION = "—";

    private final ObjectMapper mapper;
    private final URI endpoint;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(DEADLINE).proxy(ProxySelector.of(null))
            .version(HttpClient.Version.HTTP_1_1).build();

    RuleEdgeSimulatorClient(ObjectMapper mapper, @Value("${SCS_RULE_EDGE_SIM_PORT:0}") int port) {
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("SCS_RULE_EDGE_SIM_PORT must be in 0..65535");
        }
        this.mapper = mapper;
        endpoint = port == 0 ? null : URI.create("http://127.0.0.1:" + port + "/rule-deltas");
    }

    boolean enabled() {
        return endpoint != null;
    }

    EdgeNode deliver(DemoRule rule, EdgeNode node) {
        List<Param> base = rule.versionSnapshots.get(node.version());
        List<Param> target = rule.versionSnapshots.get(rule.version);
        List<ParameterChange> changes = new ArrayList<>();
        for (int i = 0; i < target.size(); i++) {
            if (base == null || i >= base.size() || !Objects.equals(base.get(i), target.get(i))) {
                changes.add(new ParameterChange(i, target.get(i)));
            }
        }
        var delta = new RuleDelta(rule.id, node.node(), base == null ? null : node.version(), rule.version,
                target.size(), changes, rule.areas, rule.riskCode, rule.actions);
        try {
            var request = HttpRequest.newBuilder(endpoint).timeout(DEADLINE)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(mapper.writeValueAsBytes(delta))).build();
            var pending = http.sendAsync(request, HttpResponse.BodyHandlers.ofByteArray());
            try {
                var response = pending.get(DEADLINE.toMillis(), TimeUnit.MILLISECONDS);
                if (response.statusCode() == 200) {
                    return fromReceipt(mapper.readTree(response.body()), node, delta);
                }
            } finally {
                pending.cancel(true);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | ExecutionException | TimeoutException e) {
            // A request may have applied even when the receipt was lost.
        }
        return unconfirmed(node);
    }

    private EdgeNode fromReceipt(JsonNode receipt, EdgeNode node, RuleDelta delta) {
        if (receipt == null || !delta.ruleId().equals(receipt.path("ruleId").asText())
                || !delta.nodeId().equals(receipt.path("nodeId").asText())
                || !delta.targetVersion().equals(receipt.path("targetVersion").asText())) {
            return unconfirmed(node);
        }
        String outcome = receipt.path("outcome").asText();
        JsonNode applied = receipt.path("appliedVersion");
        if ("APPLIED".equals(outcome) && delta.targetVersion().equals(applied.textValue())) {
            return new EdgeNode(node.node(), delta.targetVersion(), RuleStatuses.EDGE_SYNCED);
        }
        if ("REJECTED".equals(outcome)) {
            if (applied.isNull()) {
                return new EdgeNode(node.node(), UNKNOWN_VERSION, RuleStatuses.EDGE_FAILED);
            }
            if (applied.isTextual() && applied.textValue().matches("v[0-9]+\\.[0-9]+")) {
                return new EdgeNode(node.node(), applied.textValue(), RuleStatuses.EDGE_FAILED);
            }
        }
        return unconfirmed(node);
    }

    private EdgeNode unconfirmed(EdgeNode node) {
        return new EdgeNode(node.node(), node.version(), RuleStatuses.EDGE_UNCONFIRMED);
    }

    record ParameterChange(int index, Param param) {}

    record RuleDelta(String ruleId, String nodeId, String baseVersion, String targetVersion, int parameterCount,
                     List<ParameterChange> changes, List<String> areas, String riskCode, List<String> actions) {}
}
