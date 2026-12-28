package com.mt.wms.panel;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mt.wms.auth.*;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.*;
import org.springframework.web.bind.annotation.*;
import java.math.BigDecimal;
import java.util.*;
import static com.mt.wms.panel.PanelRules.*;

@RestController
@Profile("panel")
@RequestMapping("/api/v1/panels")
public class PanelController {
    @org.springframework.beans.factory.annotation.Autowired(required=false)
    private LabHealth health;

    private boolean labUser(WmsPrincipal user,HttpSession session){
        if(health==null || !"LAB".equals(user.companyCode())) return false;
        var t=tenants.current(user,session);
        return "LAB-01".equals(t.currentWarehouse().code()) && "LAB-A".equals(t.currentOwner().code());
    }
    private void requireLab(WmsPrincipal user,HttpSession session,HttpServletRequest req,boolean write){
        if(!labUser(user,session) || (write&&user.readOnly()) ||
           !Set.of("127.0.0.1","0:0:0:0:0:0:0:1","::1").contains(req.getRemoteAddr()))
            throw new org.springframework.security.access.AccessDeniedException("仅允许本机演示仓模拟设备健康");
    }
    @GetMapping("/health")
    @PreAuthorize("hasAuthority('inventory:read')")
    public ApiResponse<LabHealth.Board> health(@AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest req){
        requireLab(user,session,req,false);
        return ok(health.board(),req);
    }
    @PostMapping("/health/{action:events|recheck|signals}")
    @PreAuthorize("hasAuthority('inventory:write') and hasAuthority('inventory:read')")
    public ApiResponse<LabHealth.Receipt> receive(@PathVariable String action,@RequestBody LabHealth.Event event,
            @AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest req){
        requireLab(user,session,req,true);
        if(action.equals("signals") != Arrays.asList("NORMAL","OFFLINE","STALE","OCCUPIED").contains(event.type()))
            throw new IllegalArgumentException("请选择相应的事件入口");
        return ok(health.accept(event,action.equals("recheck")),req);
    }
    private final JdbcClient db;
    private final TenantContextService tenants;
    private final ObjectMapper json;
    private final Optional<LabSpanLayout> layout;
    PanelController(JdbcClient db,TenantContextService tenants,ObjectMapper json,Optional<LabSpanLayout> layout){
        this.layout=layout;
        this.db=db;this.tenants=tenants;this.json=json;
    }
    record Scope(long company,long warehouse,long owner,long revision){}
    record Good(String code,String name,String spec){}
    record Event(String location,String doc,String kind,BigDecimal delta,String unit,String time,String note){}
    record Run(long id,String mode,String who,String time,String input,String result){}
    record Board(long revision,List<Location> places,List<Good> goods,List<Event> events,List<Run> history,Map<String,LabSpanLayout.Layout> layouts){}
    record Setting(String code,String scenario,String threshold,Boolean locked,Boolean isolated,String limitKg,
                   String material,long revision){}
    private Scope scope(WmsPrincipal user, HttpSession session,boolean lock){
        var tenant=tenants.current(user,session);
        long wh=tenant.currentWarehouse().id(), owner=tenant.currentOwner().id();
        long rev=db.sql("SELECT revision FROM lab_panel_scope WHERE warehouse_id=? AND owner_id=?"+(lock?" FOR UPDATE":""))
                .params(wh,owner).query(Long.class).optional().orElse(0L);
        return new Scope(user.companyId(),wh,owner,rev);
    }
    private void checkVersion(Scope s,long rev){
        if(s.revision==0||rev!=s.revision)throw new IllegalArgumentException("仓库或配置已变更，请刷新看板");
    }
    private <T> ApiResponse<T> ok(T data,HttpServletRequest req){
        return ApiResponse.ok(data,String.valueOf(req.getAttribute(RequestIdFilter.ATTRIBUTE)));
    }
    private List<Good> goods(Scope s){
        return db.sql("""
             SELECT code,name,specification FROM wms_good WHERE company_id=? AND owner_id=?
             AND status='ENABLED' AND deleted_at IS NULL AND code IN ('CEM','ASH','R16','R20','R25','W08','W10') ORDER BY code
             """).params(s.company,s.owner).query((r,i)->new Good(r.getString(1),r.getString(2),r.getString(3))).list();
    }
    private List<Location> places(Scope s){
        return PlacementCatalog.read(db,s.company,s.warehouse,s.owner);
    }
    @GetMapping
    @PreAuthorize("hasAuthority('inventory:read')")
    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public ApiResponse<Board> board(@AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest req){
        Scope s=scope(user,session,false);
        if(s.revision==0)return ok(new Board(0,List.of(),List.of(),List.of(),List.of(),Map.of()),req);
        var events=db.sql("""
             SELECT l.code,t.operation_code,t.transaction_type,t.quantity_change,g.unit,
             extract(epoch from t.created_at)*1000,t.remark FROM inv_transaction t JOIN wms_location l ON l.id=t.location_id
             JOIN wms_good g ON g.id=t.good_id WHERE t.company_id=? AND t.warehouse_id=? AND t.owner_id=?
             ORDER BY t.id DESC LIMIT 1000
             """).params(s.company,s.warehouse,s.owner).query((r,i)->new Event(r.getString(1),r.getString(2),r.getString(3),
               r.getBigDecimal(4),r.getString(5),Long.toString(r.getLong(6)),r.getString(7))).list();
        var history=db.sql("""
             SELECT h.id,h.operation,u.display_name,extract(epoch from h.created_at)*1000,h.payload,h.result_body
             FROM lab_panel_run h JOIN auth_user u ON h.actor_id=u.id
             WHERE h.company_id=? AND h.warehouse_id=? AND h.owner_id=? ORDER BY h.id DESC LIMIT 30
             """).params(s.company,s.warehouse,s.owner).query((r,i)->new Run(r.getLong(1),r.getString(2),r.getString(3),
                Long.toString(r.getLong(4)),r.getString(5),r.getString(6))).list();
        var layouts=layout.map(service->service.read(s)).orElse(Map.of());
        return ok(new Board(s.revision,places(s),goods(s),events,history,layouts),req);
    }
    private void save(Scope s,WmsPrincipal user,String op,Object input,Object result) {
        try {
            db.sql("""
                INSERT INTO lab_panel_run(company_id,warehouse_id,owner_id,actor_id,operation,revision,payload,result_body)
                VALUES (?,?,?,?,?,?,?,?)
                """).params(s.company,s.warehouse,s.owner,user.userId(),op,s.revision,
                    json.writeValueAsString(input),json.writeValueAsString(result)).update();
        } catch(JsonProcessingException e){throw new IllegalStateException("无法记录试算",e);}
    }
    @PostMapping("/trial")
    @PreAuthorize("hasAuthority('inventory:write') and hasAuthority('inventory:read')")
    @Transactional(isolation=Isolation.REPEATABLE_READ)
    public ApiResponse<Result> trial(@RequestBody Input input,@AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest req) {
        Scope s=scope(user,session,false);
        checkVersion(s,input.revision());
        Map<String,String> products=new HashMap<>();
        for(Good g:goods(s))products.put(g.code,g.name);
        var locations=places(s);
        var result=run(locations,input,products,labUser(user,session)?health.exclusions(locations,input.mode()):Map.of());
        save(s,user,input.mode(),input,result);
        return ok(result,req);
    }
    @PostMapping("/layout")
    @PreAuthorize("hasAuthority('master:write') and hasAuthority('inventory:read')")
    @Transactional
    public ApiResponse<Long> layout(@RequestBody LabSpanLayout.Change in,@AuthenticationPrincipal WmsPrincipal user,
                                    HttpSession session,HttpServletRequest req) {
        var tenant=tenants.current(user,session);
        if(layout.isEmpty() || user.readOnly() || !"LAB".equals(user.companyCode()) ||
           !"LAB-01".equals(tenant.currentWarehouse().code()) || !"LAB-A".equals(tenant.currentOwner().code()))
            throw new org.springframework.security.access.AccessDeniedException("仅允许本机演示仓配置布局");
        Scope s=scope(user,session,true);
        checkVersion(s,in.revision());
        var added=layout.get().apply(s,in);
        db.sql("UPDATE lab_panel_scope SET revision=revision+1 WHERE warehouse_id=? AND owner_id=?")
            .params(s.warehouse,s.owner).update();
        save(s,user,"SPAN_LAYOUT",in,Map.of("revision",s.revision+1,"added",added));
        return ok(s.revision+1,req);
    }

    @PostMapping("/setting")
    @PreAuthorize("hasAuthority('master:write') and hasAuthority('inventory:read')")
    @Transactional
    public ApiResponse<Long> configure(@RequestBody Setting in,@AuthenticationPrincipal WmsPrincipal user,HttpSession session,HttpServletRequest req){
        Scope s=scope(user,session,true);
        checkVersion(s,in.revision);
        Location p=places(s).stream().filter(x->x.code().equals(in.code)).findFirst()
          .orElseThrow(()->new IllegalArgumentException("找不到指定仓位"));
        if(p.silo()){
            if(p.phase()!=1||in.scenario==null||!STATES.contains(in.scenario))throw new IllegalArgumentException("此仓不允许设置该状态");
            BigDecimal threshold=decimal(in.threshold,2,"高料位预警线");
            if(threshold.compareTo(BigDecimal.valueOf(30))>0)throw new IllegalArgumentException("预警线不能超过模拟仓高 30 m");
            String state=in.scenario;
            boolean missing="MISSING".equals(state);
            boolean full="FULL".equals(state),high="HIGH".equals(state);
            db.sql("UPDATE wms_silo SET high_level_m=? WHERE location_id=?").params(threshold,p.id()).update();
            db.sql("""
               UPDATE wms_silo_state SET scenario=?,feeding=?,discharging=?,fault_state=?,
               level_m=CASE WHEN ? THEN NULL WHEN ? THEN 30 WHEN ? THEN ? ELSE sample_level END,
               measured_kg=CASE WHEN ? THEN NULL WHEN ? THEN 3000000 WHEN ? THEN 2835045 ELSE sample_kg END,updated_at=now()
               WHERE silo_id=?
               """).params(state,Set.of("IN","CONFLICT").contains(state),Set.of("OUT","CONFLICT").contains(state),
                    "FAULT".equals(state)?"FAULT":"AVAILABLE",missing,full,high,threshold.max(BigDecimal.valueOf(28)),
                    missing,full,high,p.id()).update();
        }else{
            if(!"STEEL_STORAGE".equals(p.kind())||in.locked==null||in.isolated==null) throw new IllegalArgumentException("仅可配置存放位");
            BigDecimal cap=decimal(in.limitKg,3,"额定承载");
            String material=Objects.toString(in.material,"");
            if(!Set.of("","螺纹钢","盘条").contains(material))throw new IllegalArgumentException("不支持的品种");
            if(cap.compareTo(p.known())<0 || cap.compareTo(BigDecimal.valueOf(10000000))>0)
                throw new IllegalArgumentException("额定承载不可小于已知实重或超过模拟上限");
            if(!material.isEmpty()&&p.lots().stream().anyMatch(l->!material.equals(l.name())))
                throw new IllegalArgumentException("与在库品种冲突");
            db.sql("UPDATE wms_location SET lab_locked=?,lab_material=nullif(?,''),max_weight_kg=?,updated_at=now() WHERE id=?")
                .params(in.locked,material,cap,p.id()).update();
            db.sql("UPDATE wms_work_area SET lab_isolated=? WHERE warehouse_id=? AND code=? AND area_kind='STEEL_SPAN'")
                .params(in.isolated,s.warehouse,p.area()).update();
        }
        db.sql("UPDATE lab_panel_scope SET revision=revision+1 WHERE warehouse_id=? AND owner_id=?").params(s.warehouse,s.owner).update();
        save(s,user,p.silo()?"SILO_CONFIG":"STEEL_CONFIG",in,Map.of("revision",s.revision+1));
        return ok(s.revision+1,req);
    }
}
