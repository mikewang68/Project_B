package com.mt.wms.panel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.auth.TenantContextService;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import com.mt.wms.deviceinbox.DeviceInbox;
import com.mt.wms.deviceinbox.DeviceInboxConsumer;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import static com.mt.wms.panel.PanelRules.*;

@RestController
@RequestMapping("/api/v1/panels/devices")
@Profile("dev & panel")
@ConditionalOnProperty(name={"wms.panel.local","wms.device-inbox.mqtt.enabled"}, havingValue="true")
public class LabDeviceController {
    static final String SCAN = "S2-PT-EXT-06-020", TAG = "S2-PT-EXT-06-011";
    enum Kind { HAND, BUNDLE, SCALE, SILO }
    record Input(Kind kind, String label, Integer gross, Integer tare, Boolean stable,
                 String silo, BigDecimal level, boolean badQuality) {}
    record Sample(String id, Kind kind, long time, String value, String detail, String status,
                  String location, String label) {}
    record Feed(boolean connected, List<Sample> readings) {}
    record Stored(String id,String device,long observed,String payload,String label,String review,boolean conflict) {}
    private final DeviceInboxConsumer mqtt;
    private final TenantContextService tenants;
    private final JdbcClient db;
    private final ObjectMapper json;

    LabDeviceController(DeviceInboxConsumer mqtt,TenantContextService tenants,JdbcClient db,ObjectMapper json) {
        this.mqtt=mqtt;
        this.tenants=tenants;
        this.db=db;
        this.json=json;
    }

    private List<Location> scope(WmsPrincipal user,HttpSession session) {
        var tenant=tenants.current(user,session);
        if (!"LAB".equals(user.companyCode()) || !"LAB-01".equals(tenant.currentWarehouse().code())
                || !"LAB-A".equals(tenant.currentOwner().code()))
            throw new AccessDeniedException("仅允许本机 LAB-01 / LAB-A 演示范围");
        return PlacementCatalog.read(db,user.companyId(),tenant.currentWarehouse().id(),tenant.currentOwner().id());
    }

    private <T> ApiResponse<T> ok(T data,HttpServletRequest request) {
        return ApiResponse.ok(data,request.getAttribute(RequestIdFilter.ATTRIBUTE).toString());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('inventory:read') and hasAuthority('inventory:write')")
    public ApiResponse<List<String>> send(@AuthenticationPrincipal WmsPrincipal user,HttpSession session,
            @RequestBody List<Input> inputs,HttpServletRequest request) throws JsonProcessingException {
        if (user.readOnly()) throw new AccessDeniedException("只读账号不可发送");
        var places=scope(user,session);
        if (inputs.isEmpty() || inputs.size()>4) throw new IllegalArgumentException("每次发送 1 至 4 类设备");
        var batch=UUID.randomUUID().toString().replace("-","");
        var kinds=EnumSet.noneOf(Kind.class);
        var events=new LinkedHashMap<String,byte[]>();
        for (Input in:inputs) {
            if (in==null || in.kind==null || !kinds.add(in.kind)) throw new IllegalArgumentException("设备类型缺失或重复");
            String device="SIM-LAB-"+in.kind;
            String id="LAB3:"+batch+":"+device+":1";
            events.put(id,encode(in,places,device,id,System.currentTimeMillis()));
        }
        // No database writes here. Only the MQTT subscriber can produce a row in the feed.
        events.values().forEach(mqtt::publishLabEvent);
        return ok(List.copyOf(events.keySet()),request);
    }

    private static Map<String,Object> point(String code,Object value,String unit,boolean bad) {
        return Map.of("point_code",code,"value",value,"unit",unit,"quality_code",bad?"BAD":"GOOD");
    }

    static Location silo(List<Location> places,String code) {
        return places.stream().filter(p->p.silo() && p.phase()==1 && p.enabled()
                && !"STOP".equals(p.scenario()) && p.code().equals(code)).findFirst()
                .orElseThrow(()->new IllegalArgumentException("请选择在用的一期筒仓"));
    }

    static List<Map<String,Object>> points(Input in,List<Location> places) {
        boolean bad=in.badQuality;
        return switch(in.kind) {
            case HAND, BUNDLE -> {
                if (in.label==null || !in.label.matches("[A-Za-z0-9_.:-]{1,96}"))
                    throw new IllegalArgumentException("请输入有效标签");
                var scan=point(SCAN,in.label,"",bad);
                yield in.kind==Kind.HAND ? List.of(scan) : List.of(scan,point(TAG,in.label,"",bad));
            }
            case SCALE -> {
                if (in.stable==null || in.tare==null || in.gross==null || in.tare<=0 || in.gross<=in.tare || in.gross>200000)
                    throw new IllegalArgumentException("地磅要求 0 < 皮重 < 毛重 ≤ 200000 kg");
                yield List.of(point("S2-PT-IMG-05-005",in.stable,"",false),
                        point("S2-PT-IMG-05-008",in.gross,"kg",bad),point("S2-PT-IMG-05-009",in.tare,"kg",false),
                        point("S2-PT-IMG-05-007",in.gross-in.tare,"kg",false));
            }
            case SILO -> {
                silo(places,in.silo);
                if (in.level==null || in.level.scale()>2 || in.level.signum()<0 || in.level.compareTo(BigDecimal.valueOf(30))>0)
                    throw new IllegalArgumentException("模拟料位须在 0 至 30 m 之间，最多两位小数");
                yield List.of(point(DeviceInbox.LAB_LEVEL,in.level,"m",bad));
            }
        };
    }

    byte[] encode(Input in,List<Location> places,String device,String id,long now) throws JsonProcessingException {
        var payload=new LinkedHashMap<String,Object>();
        payload.put("points",points(in,places));
        if (in.kind==Kind.SILO) payload.put("location",in.silo);
        var event=new LinkedHashMap<String,Object>();
        event.put("schema_version","b.device-event.v1");
        event.put("event_id",id);
        event.put("device_id",device);
        event.put("simulated",true);
        event.put("replayed",false);
        event.put("observed_ts_ms",now);
        event.put("source_ts_ms",now);
        event.put("payload",payload);
        return json.writeValueAsBytes(Map.of("schema_version","b.device-committed.v1",
                "event_id",id,"simulated",true,"committed_ms",now,"event",event,
                "wire_sha256",DeviceInbox.hash(json.writeValueAsBytes(event))));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('inventory:read')")
    public ApiResponse<Feed> feed(@AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest request) {
        var places=scope(user,session);
        var rows=db.sql("""
            SELECT i.event_id,i.device_id,i.observed_ms,i.payload,i.label,i.review_reason,
                   EXISTS (SELECT 1 FROM wms_device_inbox_conflict c WHERE c.event_id=i.event_id)
            FROM (SELECT event_id,device_id,observed_ms,payload,label,review_reason,
                         row_number() OVER (PARTITION BY device_id ORDER BY observed_ms DESC,received_at DESC) AS rn
                  FROM wms_device_inbox WHERE event_id LIKE 'LAB3:%'
                    AND device_id IN ('SIM-LAB-HAND','SIM-LAB-BUNDLE','SIM-LAB-SCALE','SIM-LAB-SILO')) i
            WHERE i.rn<=10 ORDER BY i.observed_ms DESC,i.event_id
            """).query((r,n)->new Stored(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),
                    r.getString(5),r.getString(6),r.getBoolean(7))).list();
        return ok(new Feed(mqtt.ready(),rows.stream().map(r->describe(r,places)).toList()),request);
    }

    private static String number(BigDecimal x) {return x.stripTrailingZeros().toPlainString();}

    Sample describe(Stored r,List<Location> places) {
        Kind kind=Kind.valueOf(r.device.substring("SIM-LAB-".length()));
        try {
            if (r.conflict) throw new IllegalArgumentException("同编号内容冲突");
            JsonNode event=json.readTree(r.payload).path("event");
            if (event.path("replayed").asBoolean()) throw new IllegalArgumentException("重放事件，仅供核对");
            var payload=event.path("payload");
            var points=payload.path("points");
            if (kind==Kind.SCALE) {
                var v=DeviceInbox.parseScale(r.id,points,r.observed);
                return new Sample(r.id,kind,r.observed,number(v.netTonnes())+" t",
                        "毛重 "+v.grossKg()+" kg · 皮重 "+v.tareKg()+" kg","OK",null,null);
            }
            if (kind==Kind.SILO) {
                var loc=silo(places,payload.path("location").asText());
                var level=DeviceInbox.parseLabLevel(points);
                return new Sample(r.id,kind,r.observed,number(level)+" m",loc.code()+" · 预警 "+number(loc.threshold())+" m",
                        level.compareTo(loc.threshold())>=0?"HIGH":"OK",loc.code(),null);
            }
            if (r.review!=null || r.label==null) throw new IllegalArgumentException("扫码质量异常或标签不一致");
            if (kind==Kind.BUNDLE && points.findValues("point_code").stream().noneMatch(n->TAG.equals(n.asText())))
                throw new IllegalArgumentException("缺少捆标签测点");
            for (var place:places) for (var lot:place.lots()) for (var b:lot.labels()) {
                if (b.label().equals(r.label)) return new Sample(r.id,kind,r.observed,r.label,
                        place.code()+" · "+lot.name()+" "+lot.spec()+" · "+number(b.kg())+" kg","OK",place.code(),r.label);
            }
            return new Sample(r.id,kind,r.observed,r.label,"当前仓库与货主下未找到在库捆","UNKNOWN",null,r.label);
        } catch (IllegalArgumentException | JsonProcessingException e) {
            return new Sample(r.id,kind,r.observed,"—",e instanceof JsonProcessingException?"消息格式异常":e.getMessage(),"BAD",null,null);
        }
    }
}
