package com.mt.wms.stockin;

import com.mt.wms.auth.TenantContextService;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.deviceinbox.DeviceInbox;
import com.mt.wms.deviceinbox.DeviceInbox.Event;
import com.mt.wms.deviceinbox.DeviceInbox.ScaleReading;
import com.mt.wms.weighing.BulkWeighing;
import com.mt.wms.weighing.BulkWeighingService;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.sql.Types;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
class DeviceScanReceiptService {
    private static final int INBOX_PAGE_SIZE = 30;
    private static final String RECEIVABLE_LINES = """
            FROM stockin_order_line l
            JOIN stockin_order o ON o.id=l.order_id
            JOIN wms_good g ON g.id=l.good_id
            JOIN public.wms_device_label_binding b ON b.good_id=g.id AND b.batch_code=l.batch_code
            LEFT JOIN wms_location loc ON loc.id=l.preferred_location_id
            WHERE o.company_id=:company AND o.warehouse_id=:warehouse AND o.owner_id=:owner
              AND o.state IN ('DRAFT','RECEIVING') AND g.company_id=:company AND g.owner_id=:owner
              AND g.status='ENABLED' AND b.device_id=:device
              AND ((g.unit='捆' AND l.planned_qty-l.received_qty>=1)
                OR (lower(trim(g.unit)) IN ('吨','t') AND l.planned_qty>l.received_qty))
            """;
    private final DeviceInbox inbox;
    private final JdbcClient jdbc;
    private final TenantContextService tenants;
    private final StockinRepository orders;
    private final StockinService stockin;
    private final String deviceId;
    private final String scaleDeviceId;
    private final String scope;
    private final long maxAgeMs;

    DeviceScanReceiptService(DeviceInbox inbox, JdbcClient jdbc, TenantContextService tenants,
            StockinRepository orders, StockinService stockin,
            @Value("${WMS_DEVICE_SCANNER_ID:}") String deviceId,
            @Value("${WMS_DEVICE_SCANNER_SCOPE:}") String scope,
            @Value("${WMS_DEVICE_SCALE_ID:}") String scaleDeviceId,
            @Value("${WMS_DEVICE_SCAN_MAX_AGE_SECONDS:900}") int maxAgeSeconds) {
        if (maxAgeSeconds < 1 || maxAgeSeconds > 86400) throw new IllegalArgumentException("扫码有效期配置无效");
        if (!deviceId.isEmpty() && (!deviceId.matches("SIM-[A-Za-z0-9_.-]{1,59}")
                || !scope.matches("[1-9][0-9]*:[1-9][0-9]*:[1-9][0-9]*")))
            throw new IllegalArgumentException("扫码设备或公司、仓库、货主绑定配置无效");
        this.inbox = inbox;
        this.jdbc = jdbc;
        this.tenants = tenants;
        this.orders = orders;
        this.stockin = stockin;
        if (!scaleDeviceId.isEmpty() && (deviceId.isEmpty() || scaleDeviceId.equals(deviceId)
                || !scaleDeviceId.matches("SIM-[A-Za-z0-9_.-]{1,59}")))
            throw new IllegalArgumentException("模拟地磅绑定配置无效");
        this.deviceId = deviceId;
        this.scaleDeviceId = scaleDeviceId;
        this.scope = scope;
        this.maxAgeMs = maxAgeSeconds * 1000L;
    }

    @Transactional(readOnly = true)
    InboxPage inboxPage(int page, WmsPrincipal user, HttpSession session) {
        if (page < 1 || page > 100000) throw new IllegalArgumentException("待入库列表页码无效");
        var tenant = tenants.current(user, session);
        long company = user.companyId(), warehouse = tenant.currentWarehouse().id(), owner = tenant.currentOwner().id();
        if (!deviceInScope(company, warehouse, owner)) return new InboxPage(null, List.of(), false);

        var fetched = jdbc.sql("""
                SELECT i.event_id,i.label,i.observed_ms,i.source_ms,i.review_reason,
                  EXISTS (SELECT 1 FROM public.wms_device_inbox_conflict c WHERE c.event_id=i.event_id) AS conflicted,
                  EXISTS (SELECT 1 FROM public.inv_serial s WHERE s.company_id=:company AND s.serial_code=i.label) AS registered,
                  (r.event_id IS NOT NULL) AS posted,o.id AS order_id,o.order_code,
                  CASE WHEN o.id IS NOT NULL THEN r.operation_code END AS operation_code
                FROM public.wms_device_inbox i
                LEFT JOIN public.wms_device_receipt r ON r.event_id=i.event_id
                LEFT JOIN public.stockin_order o ON o.id=r.order_id AND o.company_id=:company
                  AND o.warehouse_id=:warehouse AND o.owner_id=:owner
                WHERE i.device_id=:device
                ORDER BY i.observed_ms DESC,i.event_id DESC
                LIMIT :limit OFFSET :offset
                """).param("device", deviceId).param("company", company).param("warehouse", warehouse).param("owner", owner)
                .param("limit", INBOX_PAGE_SIZE + 1).param("offset", (page - 1) * INBOX_PAGE_SIZE)
                .query(InboxScan.class).list();
        var scans = fetched.subList(0, Math.min(fetched.size(), INBOX_PAGE_SIZE));
        var labels = scans.stream().filter(scan -> !scan.posted() && !scan.registered())
                .map(InboxScan::label).filter(Objects::nonNull).distinct().toList();
        Map<String,List<ReceiptCandidate>> candidates = labels.isEmpty() ? Map.of() : receivableLines("""
                SELECT b.label,o.id AS order_id,o.order_code,l.id AS line_id,l.line_no,
                  g.name AS good_name,g.unit,l.batch_code,l.planned_qty-l.received_qty AS remaining_qty,
                  loc.code AS preferred_location_code
                """, " AND b.label IN (:labels) ORDER BY o.id DESC,l.line_no", company, warehouse, owner)
                .param("labels", labels).query(ReceiptCandidate.class).list().stream()
                .collect(Collectors.groupingBy(ReceiptCandidate::label));
        long now = Instant.now().toEpochMilli();
        var items = scans.stream().map(scan -> summarize(scan,
                scan.label() == null ? List.of() : candidates.getOrDefault(scan.label(), List.of()), now)).toList();
        return new InboxPage(deviceId, items, fetched.size() > INBOX_PAGE_SIZE && page < 100000);
    }

    private InboxItem summarize(InboxScan scan, List<ReceiptCandidate> candidates, long now) {
        if (scan.posted()) return scan.item(InboxStatus.RECEIVED, null, List.of(), null);
        String issue = scanIssue(scan.reviewReason(), scan.conflicted(), scan.label());
        if (issue != null) return scan.item(InboxStatus.REVIEW, issue, List.of(), null);
        if (scan.registered()) return scan.item(InboxStatus.REVIEW, "该唯一捆标签已登记库存", List.of(), null);
        String expired = timeIssue(scan.observedMs(), scan.sourceMs(), now);
        if (candidates.isEmpty()) return scan.item(InboxStatus.WAITING_MATCH,
                expired == null ? "当前仓库和货主下没有匹配的待收货明细" : "当前没有匹配的待收货明细，扫码已过期", List.of(), null);
        if (expired != null) return scan.item(InboxStatus.REVIEW, expired, List.of(), null);
        if ("捆".equals(candidates.get(0).unit()))
            return scan.item(InboxStatus.WAITING_CONFIRMATION, null, candidates, null);
        try {
            var weight = pairedWeight(scan.eventId(), scan.observedMs());
            var eligible = candidates.stream().filter(line -> line.remainingQty().compareTo(weight.netTonnes()) >= 0).toList();
            return eligible.isEmpty() ? scan.item(InboxStatus.WAITING_MATCH, "模拟地磅净重超过匹配明细的待收数量", List.of(), null)
                    : scan.item(InboxStatus.WAITING_CONFIRMATION, null, eligible, weight);
        } catch (IllegalArgumentException invalid) {
            return scan.item(InboxStatus.REVIEW, invalid.getMessage(), List.of(), null);
        }
    }

    @Transactional(readOnly = true)
    List<Preview> recent(long orderId, WmsPrincipal user, HttpSession session) {
        var tenant = tenants.current(user,session);
        long warehouse=tenant.currentWarehouse().id(), owner=tenant.currentOwner().id();
        requireDeviceScope(user.companyId(),warehouse,owner);
        var order=stockin.detail(orderId,user,session);
        long cutoff=Instant.now().toEpochMilli()-maxAgeMs;
        var ids=jdbc.sql("""
                SELECT i.event_id FROM public.wms_device_inbox i
                JOIN public.wms_device_label_binding b ON b.device_id=i.device_id AND b.label=i.label
                JOIN public.wms_good g ON g.id=b.good_id
                LEFT JOIN public.wms_device_receipt r ON r.event_id=i.event_id
                WHERE i.device_id=:device AND i.observed_ms>=:cutoff
                  AND g.company_id=:company AND g.owner_id=:owner
                  AND (r.order_id=:order OR (r.event_id IS NULL AND EXISTS (
                    SELECT 1 FROM public.stockin_order_line l
                    WHERE l.order_id=:order AND l.good_id=b.good_id AND l.batch_code=b.batch_code)))
                ORDER BY i.observed_ms DESC,i.event_id LIMIT 30
                """).param("device",deviceId).param("cutoff",cutoff).param("company",user.companyId())
                .param("owner",owner).param("order",orderId).query(String.class).list();
        return ids.stream().map(id->preview(order,inbox.event(id,deviceId),user.companyId(),warehouse,owner)).toList();
    }

    @Transactional(readOnly = true)
    Preview preview(long orderId, String eventId, WmsPrincipal user, HttpSession session) {
        var tenant = tenants.current(user, session);
        long warehouse=tenant.currentWarehouse().id(), owner=tenant.currentOwner().id();
        Event event = event(eventId,user.companyId(),warehouse,owner);
        return preview(stockin.detail(orderId,user,session),event,user.companyId(),warehouse,owner);
    }

    private Preview preview(StockinModels.OrderDetail order, Event event, long company, long warehouse, long owner) {
        var posting=posting(event.eventId());
        if (posting!=null)
            return new Preview(event.eventId(),event.label(),"该事件已收货",List.of(),null,
                    posting.orderId()==order.id()?posting:null);
        String reason=reviewReason(event);
        if (reason==null && !open(order.state())) reason="入库单已结束";
        if (reason==null && receivedLabel(company,event.label())) reason="该唯一捆标签已登记库存";
        var candidates=reason==null?matches(event,order.id(),company,warehouse,owner):List.<Match>of();
        if (reason==null && candidates.isEmpty()) reason="标签未绑定当前单据中待收货品及批次";
        ScaleReading weight=null;
        if (reason==null && candidates.get(0).weighed()) {
            try {
                weight=pairedWeight(event.eventId(),event.observedMs());
                var net=weight.netTonnes();
                candidates=candidates.stream().filter(c->c.line().remainingQty().compareTo(net)>=0).toList();
                if (candidates.isEmpty()) reason="模拟地磅净重超过待收数量";
            } catch (IllegalArgumentException invalid) {
                reason=invalid.getMessage();
            }
        }
        return new Preview(event.eventId(),event.label(),reason,candidates.stream().map(Match::line).toList(),weight,null);
    }

    @Transactional
    Posting confirm(long orderId, String eventId, long lineId, String location, WmsPrincipal user, HttpSession session) {
        var tenant=tenants.current(user,session);
        long company=user.companyId(), warehouse=tenant.currentWarehouse().id(), owner=tenant.currentOwner().id();
        Event event=event(eventId,company,warehouse,owner);
        var order=orders.lockOrder(orderId,company,warehouse,owner);
        var prior=posting(eventId);
        String code=location.trim();
        if (prior!=null) {
            if (prior.orderId()==orderId && prior.lineId()==lineId && prior.locationCode().equals(code)) return prior;
            throw new IllegalArgumentException("该事件已收货，请核对原单据");
        }
        if (!open(order.state())) throw new IllegalArgumentException("入库单已结束");
        String reason=reviewReason(event);
        if (reason!=null) throw new IllegalArgumentException(reason);
        if (receivedLabel(company,event.label())) throw new IllegalArgumentException("该唯一捆标签已登记库存");
        var match=matches(event,orderId,company,warehouse,owner).stream().filter(c->c.line().id()==lineId)
                .findFirst().orElseThrow(()->new IllegalArgumentException("标签未匹配该批次的待收货品明细"));
        String operation;
        String scaleEventId=null;
        if (match.weighed()) {
            ScaleReading weight=pairedWeight(event.eventId(),event.observedMs());
            scaleEventId=weight.eventId();
            var ticket=new BulkWeighing.Ticket(BulkWeighingService.SIMULATED_SOURCE,
                    DeviceInbox.hash(scaleEventId.getBytes(StandardCharsets.UTF_8)),
                    eventId.split(":")[0],
                    Instant.ofEpochMilli(weight.observedMs()).atOffset(ZoneOffset.UTC),
                    BigDecimal.valueOf(weight.grossKg()),BigDecimal.valueOf(weight.tareKg()),lineId,code);
            operation=stockin.receiveSimulatedWeighed(orderId,ticket,user,session).operationCode();
        } else {
            String key="DEVICE-"+DeviceInbox.hash(eventId.getBytes(StandardCharsets.UTF_8)).substring(0,48);
            var line=new StockinModels.ReceiveLineRequest(lineId,BigDecimal.ONE,code,null,
                    List.of(event.label()),"设备扫码确认收货");
            operation=stockin.receive(orderId,new StockinModels.ReceiveRequest(key,false,List.of(line)),user,session).operationCode();
        }
        jdbc.sql("""
                INSERT INTO public.wms_device_receipt(event_id,order_id,line_id,location_code,operation_code,confirmed_by,scale_event_id)
                VALUES (:event,:order,:line,:location,:operation,:user,:scale)
                """).param("event",eventId).param("order",orderId).param("line",lineId).param("location",code)
                .param("operation",operation).param("user",user.userId())
                .param("scale",scaleEventId,Types.VARCHAR).update();
        return new Posting(eventId,orderId,lineId,code,operation,scaleEventId);
    }

    private ScaleReading pairedWeight(String eventId, long observedMs) {
        if (scaleDeviceId.isEmpty()) throw new IllegalArgumentException("当前仓库和货主未配置模拟地磅");
        var identity=eventId.split(":");
        String paired=String.join(":",identity[0],identity[1],scaleDeviceId,identity[3]);
        var weight=inbox.scale(paired,scaleDeviceId)
                .orElseThrow(()->new IllegalArgumentException("等待同一批次的模拟地磅事件"));
        if (!fresh(weight.observedMs(),Instant.now().toEpochMilli()) || Math.abs(weight.observedMs()-observedMs)>maxAgeMs)
            throw new IllegalArgumentException("配套称重时间超出有效范围");
        return weight;
    }

    private Event event(String eventId, long company, long warehouse, long owner) {
        if (eventId.isBlank() || eventId.length() > 255) throw new IllegalArgumentException("设备事件编号无效");
        requireDeviceScope(company,warehouse,owner);
        return inbox.event(eventId,deviceId);
    }

    private void requireDeviceScope(long company,long warehouse,long owner) {
        if (!deviceInScope(company,warehouse,owner))
            throw new IllegalArgumentException("当前仓库和货主未绑定扫码设备");
    }

    private boolean deviceInScope(long company,long warehouse,long owner) {
        return !deviceId.isEmpty() && scope.equals(company+":"+warehouse+":"+owner);
    }

    private Posting posting(String eventId) {
        return jdbc.sql("""
                SELECT event_id, order_id, line_id, location_code, operation_code, scale_event_id
                FROM public.wms_device_receipt WHERE event_id=:event
                """).param("event", eventId).query(Posting.class).optional().orElse(null);
    }

    private boolean receivedLabel(long company, String label) {
        return jdbc.sql("SELECT id FROM public.inv_serial WHERE company_id=:company AND serial_code=:label")
                .param("company", company).param("label", label).query(Long.class).optional().isPresent();
    }

    private JdbcClient.StatementSpec receivableLines(String projection, String filter, long company, long warehouse, long owner) {
        return jdbc.sql(projection + RECEIVABLE_LINES + filter).param("company",company).param("warehouse",warehouse)
                .param("owner",owner).param("device",deviceId);
    }

    private List<Match> matches(Event event, long orderId, long company, long warehouse, long owner) {
        var eligible=receivableLines("SELECT l.id,(g.unit<>'捆') AS weighed\n",
                " AND l.order_id=:order AND b.label=:label",company,warehouse,owner)
                .param("order",orderId).param("label",event.label()).query(Eligibility.class).list();
        var lines=orders.lines(orderId);
        return eligible.stream().flatMap(e->lines.stream().filter(l->l.id()==e.id())
                .map(l->new Match(l,e.weighed()))).toList();
    }

    private String reviewReason(Event event) {
        String issue = scanIssue(event.reviewReason(), event.reviewReason() == null && inbox.conflicted(event.eventId()), event.label());
        return issue == null ? timeIssue(event.observedMs(), event.sourceMs(), Instant.now().toEpochMilli()) : issue;
    }

    private static String scanIssue(String reviewReason, boolean conflicted, String label) {
        if (reviewReason != null) return reviewReason;
        if (conflicted) return "扫码事件内容冲突，请重新扫码";
        return label == null ? "设备事件没有有效标签" : null;
    }

    private String timeIssue(long observedMs, Long sourceMs, long now) {
        if (!fresh(observedMs, now) || (sourceMs != null && !fresh(sourceMs, now)))
            return "事件时间超出有效范围，请重新扫码";
        return null;
    }

    private boolean fresh(long time, long now) { return time >= now - maxAgeMs && time <= now + 5000; }
    private static boolean open(String state) { return !"COMPLETED".equals(state) && !"CANCELLED".equals(state); }

    private record Eligibility(long id, boolean weighed) {}
    private record Match(StockinModels.LineView line, boolean weighed) {}
    record Preview(String eventId, String label, String reviewReason, List<StockinModels.LineView> matches,
                   ScaleReading scale, Posting posting) {}
    record Posting(String eventId, long orderId, long lineId, String locationCode, String operationCode,
                   String scaleEventId) {}
    enum InboxStatus { WAITING_MATCH, WAITING_CONFIRMATION, RECEIVED, REVIEW }
    record InboxPage(String deviceId, List<InboxItem> items, boolean hasMore) {}
    record InboxItem(String eventId, String label, Instant observedAt, InboxStatus status, String reason,
                     List<ReceiptCandidate> candidates, ScaleReading scale, Long orderId, String orderCode, String operationCode) {}
    record ReceiptCandidate(String label, long orderId, String orderCode, long lineId, int lineNo, String goodName,
                            String unit, String batchCode, BigDecimal remainingQty, String preferredLocationCode) {}
    private record InboxScan(String eventId, String label, long observedMs, Long sourceMs, String reviewReason, boolean conflicted,
                             boolean registered, boolean posted, Long orderId, String orderCode, String operationCode) {
        InboxItem item(InboxStatus status, String reason, List<ReceiptCandidate> candidates, ScaleReading scale) {
            return new InboxItem(eventId, label, Instant.ofEpochMilli(observedMs), status, reason,
                    candidates, scale, orderId, orderCode, operationCode);
        }
    }
}
