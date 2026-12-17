package com.bproject.safety.module.interlock;

import static com.bproject.safety.module.interlock.PilotWmsChecks.MeteringCheck;
import static com.bproject.safety.module.interlock.PsmsPilotProtocol.SITE;

import com.bproject.safety.common.error.ApiException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/** Local simulation adapter. The Java service owns authentication, scope and WMS calls. */
final class PilotWorkChains implements AutoCloseable {
    private final ObjectMapper mapper;
    private final PilotWmsClient wms;
    private final PsmsPilotStore store;
    private final PilotWmsChecks warehouse;
    private final Path runner;
    private final String python;
    private final ExecutorService pipe = Executors.newSingleThreadExecutor();
    private Process process;
    private BufferedReader replies;
    private BufferedWriter requests;
    private boolean stopped;

    PilotWorkChains(ObjectMapper mapper, PilotWmsClient wms, PsmsPilotStore store, String runner, String python) {
        this.mapper = mapper;
        this.wms = wms;
        this.store = store;
        this.warehouse = new PilotWmsChecks(store);
        this.runner = runner.isBlank() ? null : Path.of(runner).toAbsolutePath().normalize();
        this.python = python;
        if (this.runner != null && !Files.isRegularFile(this.runner)) {
            throw new IllegalStateException("找不到本机作业链仿真程序");
        }
    }

    synchronized ResponseEntity<JsonNode> exchange(String run, String chain, String method, String path,
                                                   String source, JsonNode body, String trace) {
        if (runner == null || stopped) throw unavailable();
        if (body.toString().length() > 262_144) throw ApiException.badRequest("仿真报文超过长度限制");
        ObjectNode command = mapper.createObjectNode().put("run", run).put("chain", chain).put("method", method)
                .put("path", path).put("source", source);
        command.set("body", body);
        if (path.endsWith("/permit-requests") || path.endsWith("/start")) {
            JsonNode meta = call(command.put("operation", "prepare")).path("warehouse");
            if (meta.isObject()) command.set("warehouse_check", warehouse(meta, run, trace));
        }
        JsonNode reply = call(command.put("operation", "request"));
        if (!(reply.path("body") instanceof ObjectNode result)) throw unavailable();
        int status = reply.path("status").asInt(500);
        result.put("simulated", true).put("site_id", SITE);
        if (trace != null) result.put("trace_id", trace);
        return ResponseEntity.status(status).body(result);
    }

    private ObjectNode warehouse(JsonNode meta, String run, String trace) {
        Instant now = Instant.parse(meta.path("now").asText());
        String task = meta.path("task_id").asText();
        String direction = meta.path("direction").asText();
        ObjectNode check;
        if (meta.path("kind").asText().equals("STEEL")) {
            String span = meta.path("span_code").asText();
            String location = meta.path("location_code").asText();
            var reading = wms.steel(task, span, location, direction, trace);
            check = store.transaction(() -> warehouse.steel(reading, span, location, direction, meta.path("binding"),
                    (ObjectNode) meta.path("clearance"), now, trace, run + "/"));
        } else {
            String silo = meta.path("silo_id").asText();
            var reading = wms.silo(task, silo, direction, meta.path("vehicle_id").textValue(),
                    meta.path("vehicle_trip_id").textValue(), trace);
            check = warehouse.silo(reading, silo, MeteringCheck.valueOf(meta.path("kind").asText()), meta.path("binding"), now);
        }
        return check;
    }

    private JsonNode call(ObjectNode command) {
        var exchange = pipe.submit(() -> {
            if (process == null) {
                process = new ProcessBuilder(python, "-I", "-B", "-u", runner.toString())
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start();
                requests = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
                replies = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            }
            requests.write(mapper.writeValueAsString(command));
            requests.newLine();
            requests.flush();
            String reply = replies.readLine();
            if (reply == null) throw new IOException("The work-chain simulator disconnected");
            return mapper.readTree(reply);
        });
        try {
            return exchange.get(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            org.slf4j.LoggerFactory.getLogger(PilotWorkChains.class).warn("本机作业链仿真通信中断", e);
        }
        exchange.cancel(true);
        close();
        throw unavailable();
    }

    @Override
    public synchronized void close() {
        stopped = true;
        pipe.shutdownNow();
        if (process != null) process.destroyForcibly();
    }

    private static ApiException unavailable() {
        return new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "WORK_CHAIN_UNAVAILABLE", "本机作业链仿真暂不可用");
    }
}
