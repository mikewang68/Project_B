package com.mt.wms.trust;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Captures immutable facts inside the inventory transaction; never calls a remote service. */
@Service
public class TrustOutbox {
  private final JdbcClient db;
  private final ObjectMapper json;
  private final boolean enabled;
  private final Set<String> allowedScopes;

  public TrustOutbox(
      JdbcClient db, ObjectMapper json, @Value("${wms.trust.enabled:false}") boolean enabled,
      @Value("${wms.trust.scope-keys:}") String scopeKeys) {
    this.db = db;
    this.json = json;
    this.enabled = enabled;
    this.allowedScopes = Set.copyOf(Arrays.stream(scopeKeys.split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList());
    if (enabled && allowedScopes.isEmpty()) throw new IllegalStateException("存证接入须配置业务范围");
  }

  public void receipt(long id) {
    capture(id, false);
  }

  public void shipment(long id) {
    capture(id, true);
  }

  private void capture(long id, boolean shipment) {
    if (!enabled) return;
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("存证快照必须与库存业务处于同一事务");
    String sql =
        shipment
            ? """
SELECT e.id,e.company_id,e.warehouse_id,e.owner_id,e.operator_user_id,e.created_at,e.quantity,e.operation_code,
  a.id AS allocation_id,b.good_id,b.batch_code,b.supplier_code,b.lpn,b.quality_type,
  g.code AS good_code,g.unit,l.code AS location_code,u.username,u.display_name,
  c.code AS company_code,w.code AS warehouse_code,o.code AS owner_code,x.order_code,x.receiver_name
FROM stockout_event e JOIN stockout_allocation a ON a.id=e.allocation_id
JOIN inv_balance b ON b.id=a.balance_id JOIN wms_good g ON g.id=b.good_id
JOIN wms_location l ON l.id=b.location_id JOIN auth_user u ON u.id=e.operator_user_id
JOIN auth_company c ON c.id=e.company_id JOIN wms_warehouse w ON w.id=e.warehouse_id
JOIN wms_owner o ON o.id=e.owner_id JOIN stockout_order x ON x.id=e.order_id
WHERE e.id=:id AND e.event_type='SHIP'
"""
            : """
SELECT r.*,g.code AS good_code,g.unit,l.code AS location_code,u.username,u.display_name,
  c.code AS company_code,w.code AS warehouse_code,o.code AS owner_code,x.order_code
FROM stockin_receipt r JOIN wms_good g ON g.id=r.good_id JOIN wms_location l ON l.id=r.location_id
JOIN auth_user u ON u.id=r.operator_user_id JOIN auth_company c ON c.id=r.company_id
JOIN wms_warehouse w ON w.id=r.warehouse_id JOIN wms_owner o ON o.id=r.owner_id
JOIN stockin_order x ON x.id=r.order_id WHERE r.id=:id
""";
    Map<String, Object> r = db.sql(sql).param("id", id).query().singleRow();
    String sourceId = (shipment ? "SHIP-" : "RECEIPT-") + id;
    var details = new TreeMap<String, String>();
    for (String[] pair :
        new String[][] {
          {"companyCode", "company_code"},
          {"warehouseCode", "warehouse_code"},
          {"ownerCode", "owner_code"},
          {"operatorId", "operator_user_id"},
          {"operatorName", "display_name"},
          {"operatorUsername", "username"},
          {"operationCode", "operation_code"},
          {"orderCode", "order_code"},
          {"qualityType", "quality_type"},
          {"lpn", "lpn"}
        }) details.put(pair[0], Objects.toString(r.get(pair[1]), ""));
    details.put("evidenceStatus", "NOT_PROVIDED");
    List<String> refs = new ArrayList<>();
    if (shipment) {
      details.put("allocationId", Objects.toString(r.get("allocation_id"), ""));
      refs =
          db
              .sql(
                  "SELECT id FROM stockin_receipt WHERE company_id=:c AND warehouse_id=:w AND"
                      + " owner_id=:o AND good_id=:g AND batch_code=:b AND created_at<=:t ORDER BY"
                      + " id")
              .param("c", r.get("company_id"))
              .param("w", r.get("warehouse_id"))
              .param("o", r.get("owner_id"))
              .param("g", r.get("good_id"))
              .param("b", r.get("batch_code"))
              .param("t", r.get("created_at"))
              .query(Long.class)
              .list()
              .stream()
              .map(v -> "WMS:RECEIPT-" + v)
              .toList();
      details.put("sourceRelation", "同货品同批次收货来源集合；不代表各次收货的消耗比例");
    }
    Map<String, Object> payload = new TreeMap<>();
    payload.put("sourceSystem", "WMS");
    payload.put("sourceEventId", sourceId);
    payload.put("eventType", shipment ? "DISPATCH" : "WAREHOUSE_IN");
    payload.put("businessObjectId", r.get("order_code"));
    payload.put("batchId", r.get("batch_code"));
    Object time = r.get("created_at");
    payload.put(
        "occurredAt",
        time instanceof java.sql.Timestamp t
            ? t.toInstant().toString()
            : ((OffsetDateTime) time).toInstant().toString());
    payload.put("quantity", r.get("quantity"));
    payload.put("unit", r.get("unit"));
    payload.put("location", r.get("location_code"));
    payload.put("supplier", r.get("supplier_code"));
    payload.put("receiver", r.get("receiver_name"));
    payload.put("details", details);
    payload.put("relatedEventRefs", refs);
    payload.put("evidenceIds", List.of());
    String blocked = "";
    if (Objects.toString(r.get("unit"), "").isBlank()
        || Objects.toString(r.get("batch_code"), "-").equals("-")) blocked = "业务快照缺少单位或实际批次";
    if (shipment && refs.isEmpty()) blocked = "发运尚无可核实的收货来源关联";
    if (refs.size() > 80) blocked = "收货来源超过 80 条，需要先评审批次关联口径";
    String scope =
        details.get("companyCode")
            + "/"
            + details.get("warehouseCode")
            + "/"
            + details.get("ownerCode");
    if (!allowedScopes.contains(scope)) return;
    try {
      db.sql(
              "INSERT INTO trust_outbox(id,scope_key,payload,state,last_error)"
                  + " VALUES(:id,:scope,:payload,:state,:error)")
          .param("id", sourceId)
          .param("scope", scope)
          .param("payload", json.writeValueAsString(payload))
          .param("state", blocked.isEmpty() ? "READY" : "BLOCKED")
          .param("error", blocked.isEmpty() ? null : blocked)
          .update();
    } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
      throw new IllegalStateException("业务事实快照无法保存", e);
    }
  }
}
