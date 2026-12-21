package com.mt.wms.trust;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "wms.trust.enabled", havingValue = "true")
public class TrustSender {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final Path config;
  private final HttpClient http =
      HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

  public record Destination(String baseUrl, String tokenFile) {}

  public record Config(Map<String, Destination> scopes) {}

  public TrustSender(
      JdbcClient db, ObjectMapper json, @Value("${wms.trust.config}") String config) {
    this.db = db;
    this.json = json;
    this.config = Path.of(config);
  }

  @Scheduled(fixedDelay = 5000)
  public void poll() {
    for (var row :
        db.sql(
                "SELECT * FROM trust_outbox WHERE (state IN ('READY','ACCEPTED') AND"
                    + " next_at<=CURRENT_TIMESTAMP) OR (state='SENDING' AND"
                    + " lease_until<CURRENT_TIMESTAMP) ORDER BY created_at LIMIT 10")
            .query()
            .listOfRows()) {
      String id = (String) row.get("id"), lease = UUID.randomUUID().toString();
      int claimed =
          db.sql(
                  "UPDATE trust_outbox SET"
                      + " state='SENDING',lease_token=:lease,lease_until=CURRENT_TIMESTAMP+INTERVAL"
                      + " '60 seconds',attempts=attempts+1 WHERE id=:id AND ((state IN"
                      + " ('READY','ACCEPTED') AND next_at<=CURRENT_TIMESTAMP) OR (state='SENDING'"
                      + " AND lease_until<CURRENT_TIMESTAMP))")
              .param("lease", lease)
              .param("id", id)
              .update();
      if (claimed != 1) continue;
      try {
        Config settings = json.readValue(Files.readString(config), Config.class);
        Destination d = settings.scopes().get((String) row.get("scope_key"));
        if (d == null) throw new IllegalStateException("来源范围尚未配置发送目标");
        String token = Files.readString(Path.of(d.tokenFile())).trim();
        String event = (String) row.get("trust_event_id");
        var request =
            HttpRequest.newBuilder(
                    URI.create(
                        d.baseUrl().replaceAll("/$", "")
                            + "/api/v1/integrations/wms/events"
                            + (event == null ? "" : "/" + event)))
                .timeout(Duration.ofSeconds(15))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json");
        if (event == null)
          request.POST(HttpRequest.BodyPublishers.ofString((String) row.get("payload")));
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200 && response.statusCode() != 202) {
          finish(
              id,
              lease,
              response.statusCode() == 400 || response.statusCode() == 401
                  || response.statusCode() == 403 || response.statusCode() == 404
                  || response.statusCode() == 409 || response.statusCode() == 413
                  ? "BLOCKED"
                  : event == null ? "READY" : "ACCEPTED",
              null,
              null,
              null,
              null,
              "TRUST 返回 " + response.statusCode());
          continue;
        }
        if (!response.headers().firstValue("Content-Type").orElse("").contains("application/json"))
          throw new IllegalStateException("TRUST 未返回 JSON");
        var result = json.readTree(response.body());
        String eid = result.path("id").asText();
        if (!eid.matches("[a-f0-9-]{36}")) throw new IllegalStateException("TRUST 未返回接收凭证");
        String file = result.path("fileState").asText(result.path("file_state").asText());
        String chain = result.path("chainState").asText(result.path("chain_state").asText());
        String tid = result.path("txId").asText(result.path("tx_id").asText());
        finish(
            id,
            lease,
            "COMMITTED".equals(chain) && "STORED".equals(file) ? "DONE"
                : "FAILED".equals(chain) || "FAILED".equals(file) ? "BLOCKED" : "ACCEPTED",
            eid,
            file,
            chain,
            tid,
            result.path("lastError").asText(""));
      } catch (Exception e) {
        boolean interrupted = e instanceof InterruptedException;
        if (interrupted) Thread.currentThread().interrupt();
        finish(
            id,
            lease,
            row.get("trust_event_id") == null ? "READY" : "ACCEPTED",
            null,
            null,
            null,
            null,
            "发送或状态查询失败；保留原始快照稍后重试");
        if (interrupted) return;
      }
    }
  }

  private void finish(
      String id,
      String lease,
      String state,
      String event,
      String file,
      String chain,
      String tid,
      String error) {
    db.sql(
            "UPDATE trust_outbox SET"
                + " state=:state,trust_event_id=COALESCE(:event,trust_event_id),file_state=COALESCE(:file,file_state),chain_state=COALESCE(:chain,chain_state),tx_id=COALESCE(:tid,tx_id),last_error=:error,lease_token=NULL,lease_until=NULL,next_at=CURRENT_TIMESTAMP+INTERVAL"
                + " '30 seconds' WHERE id=:id AND lease_token=:lease")
        .param("state", state)
        .param("event", event)
        .param("file", file)
        .param("chain", chain)
        .param("tid", tid)
        .param("error", error)
        .param("id", id)
        .param("lease", lease)
        .update();
  }
}
