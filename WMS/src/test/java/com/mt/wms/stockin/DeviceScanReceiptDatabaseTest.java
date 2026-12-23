package com.mt.wms.stockin;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.deviceinbox.DeviceInbox;
import com.mt.wms.fixture.LocalWarehouseDbFixture;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;

@EnabledIfEnvironmentVariable(named="WMS_DEVICE_SCANNER_ID", matches="SIM-TEST-HANDHELD")
class DeviceScanReceiptDatabaseTest extends LocalWarehouseDbFixture {
    private static final String DEVICE = "SIM-TEST-HANDHELD";
    private static final String ID = "RUN-TEST:BOOT-1:" + DEVICE + ":1";
    @Autowired DeviceInbox inbox;
    @Autowired DeviceScanReceiptService scans;
    @Autowired StockinService stockin;
    @Autowired ObjectMapper json;

    @Test void persistsTheEventAndOnlyReceivesOneBundleAfterExplicitConfirmation() throws Exception {
        var user = counter();
        bind("WMS:stockin","FIX_REGION",false,"VIEW","ADD","EDIT");
        var wrongBatch = create("scan-db-2", "OTHER-BATCH");
        int beforeScanOrders = stockin.list(user, session).size();
        long time = Instant.now().toEpochMilli();
        byte[] body = body(ID, "GOOD", time);
        inbox.store(ID, body);
        inbox.store(ID, body);
        assertEquals(0, jdbc.sql("SELECT count(*) FROM public.wms_device_inbox_conflict WHERE event_id=:id")
                .param("id", ID).query(Integer.class).single());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM public.wms_device_inbox WHERE event_id=:id")
                .param("id", ID).query(Integer.class).single());
        var unmatched = inboxItem(ID);
        assertEquals(DeviceScanReceiptService.InboxStatus.WAITING_MATCH, unmatched.status());
        assertTrue(unmatched.candidates().isEmpty());
        assertEquals(beforeScanOrders, stockin.list(user, session).size());
        assertEquals(0, available("T-SCAN").signum());
        var order = create("scan-db-1", "TEST-BATCH");
        var matching = inboxItem(ID);
        assertEquals(DeviceScanReceiptService.InboxStatus.WAITING_CONFIRMATION, matching.status());
        assertEquals(List.of(order.id()), matching.candidates().stream().map(DeviceScanReceiptService.ReceiptCandidate::orderId).toList());
        assertTrue(scans.preview(wrongBatch.id(), ID, user, session).matches().isEmpty());
        var candidate = scans.preview(order.id(), ID, user, session);
        assertEquals(1, candidate.matches().size());
        long line = candidate.matches().get(0).id();
        assertThrows(IllegalArgumentException.class, () -> scans.confirm(order.id(), ID, line, "MISSING", user, session));
        assertEquals(0, available("T-SCAN").signum());

        var confirmed = scans.confirm(order.id(), ID, line, "STAGE", user, session);
        assertEquals(confirmed, scans.confirm(order.id(), ID, line, "STAGE", user, session));
        assertEquals(confirmed, scans.preview(order.id(), ID, user, session).posting());
        var received = inboxItem(ID);
        assertEquals(DeviceScanReceiptService.InboxStatus.RECEIVED, received.status());
        assertEquals(order.orderCode(), received.orderCode());
        assertEquals(confirmed.operationCode(), received.operationCode());
        assertThrows(IllegalArgumentException.class, () -> scans.confirm(wrongBatch.id(), ID, wrongBatch.lines().get(0).id(),
                "STAGE", user, session));
        assertEquals(0, qty("1").compareTo(available("T-SCAN")));
        assertEquals(1, stockin.receipts(order.id(), user, session).size());
        assertEquals(1, jdbc.sql("SELECT count(*) FROM inv_transaction WHERE operation_code=:code")
                .param("code", confirmed.operationCode()).query(Integer.class).single());
        var repeatedLabel = "RUN-TEST:BOOT-1:" + DEVICE + ":3";
        inbox.store(repeatedLabel, body(repeatedLabel, "GOOD", time));
        assertEquals("该唯一捆标签已登记库存", scans.preview(order.id(), repeatedLabel, user, session).reviewReason());
        assertThrows(IllegalArgumentException.class, () -> scans.confirm(order.id(), repeatedLabel, line, "STAGE", user, session));
        assertEquals(0, qty("1").compareTo(available("T-SCAN")));

        var badId = "RUN-TEST:BOOT-1:" + DEVICE + ":2";
        inbox.store(badId, body(badId, "BAD", time));
        assertNotNull(scans.preview(wrongBatch.id(), badId, user, session).reviewReason());
        assertThrows(IllegalArgumentException.class, () -> scans.confirm(wrongBatch.id(), badId,
                wrongBatch.lines().get(0).id(), "STAGE", user, session));
        bind("WMS:stockin","FIX_OTHER_REGION",false,"VIEW","EDIT");
        assertThrows(IllegalArgumentException.class, () -> scans.preview(order.id(), ID, user, session));
        var otherScope = scans.inboxPage(1, user, session);
        assertNull(otherScope.deviceId());
        assertTrue(otherScope.items().isEmpty());
    }

    private DeviceScanReceiptService.InboxItem inboxItem(String id) {
        return scans.inboxPage(1, counter(), session).items().stream().filter(row -> id.equals(row.eventId()))
                .findFirst().orElseThrow();
    }

    @Test void retainsConflictingBytesOnceWithoutReplacingTheOriginal() throws Exception {
        var eventId = "RUN-CONFLICT:BOOT-1:" + DEVICE + ":1";
        long time = Instant.now().toEpochMilli();
        byte[] original = body(eventId, "GOOD", time);
        byte[] conflict = body(eventId, "BAD", time);
        inbox.store(eventId, original);
        inbox.store(eventId, conflict);
        inbox.store(eventId, conflict);

        assertEquals(DeviceInbox.hash(original), jdbc.sql("""
                SELECT payload_sha256 FROM public.wms_device_inbox WHERE event_id=:id
                """).param("id", eventId).query(String.class).single());
        assertEquals("SIM-TEST-TAG", inbox.event(eventId, DEVICE).label());
        assertEquals(List.of(new String(conflict, StandardCharsets.UTF_8)), jdbc.sql("""
                SELECT payload FROM public.wms_device_inbox_conflict WHERE event_id=:id AND payload_sha256=:digest
                """).param("id", eventId).param("digest", DeviceInbox.hash(conflict)).query(String.class).list());
        assertEquals(1, jdbc.sql("""
                SELECT count(*) FROM public.wms_device_inbox_conflict WHERE event_id=:id
                """).param("id", eventId).query(Integer.class).single());
        assertEquals(0, jdbc.sql("""
                SELECT count(*) FROM public.wms_device_receipt WHERE event_id=:id
                """).param("id", eventId).query(Integer.class).single());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="WMS_DEVICE_SCALE_ID",matches="SIM-TEST-SCALE")
    void pairsBySampleAndPostsMeasuredTonnesOnce() throws Exception {
        var user=counter();
        bind("WMS:stockin","FIX_REGION",false,"VIEW","ADD","EDIT");
        var line=new StockinModels.LineRequest("T-IN",qty("25"),"STAGE",null,null,null,null,
                "TEST-ASH",null,null);
        var order=stockin.create(new StockinModels.CreateRequest("NORMAL","CUSTOM",null,null,null,null,
                null,"scan-ash-order",List.of(line)),user,session);
        long lineId=order.lines().get(0).id();
        long now=Instant.now().toEpochMilli();
        var scanId="RUN-ASH:BOOT-1:"+DEVICE+":1";
        var scaleId="RUN-ASH:BOOT-1:SIM-TEST-SCALE:1";
        var scan=json.readTree(body(scanId,"GOOD",now));
        for (var point:scan.path("event").path("payload").path("points"))
            ((com.fasterxml.jackson.databind.node.ObjectNode)point).put("value","SIM-TEST-ASH");
        inbox.store(scanId,json.writeValueAsBytes(scan));
        inbox.store("RUN-ASH:BOOT-1:SIM-TEST-SCALE:2",
                scaleBody("RUN-ASH:BOOT-1:SIM-TEST-SCALE:2",true,now));
        var waiting=scans.recent(order.id(),user,session).get(0);
        assertEquals(scanId,waiting.eventId());
        assertNotNull(waiting.reviewReason());
        assertNull(waiting.scale());
        assertThrows(IllegalArgumentException.class,()->scans.confirm(order.id(),scanId,lineId,"STAGE",user,session));
        var before=available("T-IN");
        inbox.store(scaleId,scaleBody(scaleId,true,now));
        var preview=scans.preview(order.id(),scanId,user,session);
        assertNull(preview.reviewReason());
        assertEquals(qty("20.125"),preview.scale().netTonnes());
        assertEquals(scaleId,preview.scale().eventId());
        var posted=scans.confirm(order.id(),scanId,lineId,"STAGE",user,session);
        assertEquals(posted,scans.confirm(order.id(),scanId,lineId,"STAGE",user,session));
        assertEquals(scaleId,posted.scaleEventId());
        assertEquals(0,qty("20.125").compareTo(available("T-IN").subtract(before)));
        assertEquals(1,stockin.receipts(order.id(),user,session).size());
        assertEquals(1,jdbc.sql("SELECT count(*) FROM public.stock_weighing WHERE order_id=:id")
                .param("id",order.id()).query(Integer.class).single());
        bind("WMS:stockin","FIX_OTHER_REGION",false,"VIEW","EDIT");
        assertThrows(IllegalArgumentException.class,()->scans.recent(order.id(),user,session));
    }

    private byte[] scaleBody(String id,boolean stable,long time) throws Exception {
        var event=json.createObjectNode().put("schema_version","b.device-event.v1").put("simulated",true)
                .put("event_id",id).put("device_id","SIM-TEST-SCALE").put("replayed",false)
                .put("observed_ts_ms",time).putNull("source_ts_ms");
        var points=event.putObject("payload").putArray("points");
        points.addObject().put("point_code","S2-PT-IMG-05-005").put("quality_code","GOOD").put("value",stable);
        points.addObject().put("point_code","S2-PT-IMG-05-008").put("quality_code","GOOD").put("value",30125).put("unit","kg");
        points.addObject().put("point_code","S2-PT-IMG-05-009").put("quality_code","GOOD").put("value",10).put("unit","t");
        points.addObject().put("point_code","S2-PT-IMG-05-007").put("quality_code","GOOD").put("value",20.125).put("unit","t");
        return json.writeValueAsBytes(Map.of("schema_version","b.device-committed.v1",
                "simulated",true,"event_id",id,"event",event,"committed_ms",time,"wire_sha256","2".repeat(64)));
    }

    private StockinModels.OrderDetail create(String key, String batch) {
        var line = new StockinModels.LineRequest("T-SCAN", qty("2"), "STAGE", null, null, null,
                null, batch, null, null);
        return stockin.create(new StockinModels.CreateRequest("NORMAL","CUSTOM",null,null,null,
                null,null,key,List.of(line)), counter(), session);
    }

    private byte[] body(String id, String quality, long time) throws Exception {
        var event = json.createObjectNode().put("schema_version", "b.device-event.v1").put("simulated", true)
                .put("event_id", id).put("device_id", DEVICE).put("replayed", false).put("observed_ts_ms", time)
                .putNull("source_ts_ms");
        var points = event.putObject("payload").putArray("points");
        for (String code : List.of("S2-PT-EXT-06-020", "S2-PT-EXT-06-011"))
            points.addObject().put("point_code", code).put("quality_code", quality).put("value", "SIM-TEST-TAG");
        return json.writeValueAsBytes(Map.of("schema_version", "b.device-committed.v1",
                "simulated", true, "event_id", id, "event", event, "committed_ms", time, "wire_sha256", "1".repeat(64)));
    }
}
