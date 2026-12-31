package com.mt.wms.sys;

import com.mt.wms.auth.TenantContextService;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.auth.sso.WmsCentralScope;
import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/panels/sys-params")
@PreAuthorize("hasAuthority('master:write') and hasAuthority('inventory:read')")
public class SteelLayoutController {
    private final SteelLayout layout;
    private final TenantContextService tenants;
    private final SysClient sys;
    SteelLayoutController(SteelLayout layout,TenantContextService tenants,SysClient sys){
        this.layout=layout;this.tenants=tenants;this.sys=sys;
    }
    public record Change(int expectedSpanCount,int expectedSlotsPerSpan,String expectedRevision,String reason){}
    @GetMapping("/apply-plan")
    public ResponseEntity<?> plan(@AuthenticationPrincipal WmsPrincipal user,HttpServletRequest req){
        return run(user,req,null);
    }
    @PostMapping("/apply")
    public ResponseEntity<?> apply(@AuthenticationPrincipal WmsPrincipal user,HttpServletRequest req,@RequestBody Change change){
        if(change==null || change.reason()==null || change.reason().isBlank() || change.reason().length()>200)
            return error(req,"INVALID_REASON","请填写 1 至 200 字的变更原因",null,400);
        return run(user,req,change);
    }
    private ResponseEntity<?> run(WmsPrincipal user,HttpServletRequest req,Change change){
        var c=WmsCentralScope.current(req);
        if(user.readOnly()||!WmsCentralScope.layoutAdmin(c))throw new AccessDeniedException("仅限授权仓储管理员");
        var tenant=tenants.current(user,req.getSession());
        var target=sys.liveLayout();
        if(!"SYS".equals(target.source()))return error(req,"SYS_UNAVAILABLE","未获取在线 SYS 参数，禁止应用",null,409);
        try{
            var data=layout.execute(user.companyId(),tenant.currentWarehouse().id(),target,change,c);
            return ResponseEntity.ok(ApiResponse.ok(data,id(req)));
        }catch(SteelLayout.Conflict e){return error(req,e.code,e.getMessage(),e.plan,409);}
        catch(org.springframework.dao.ConcurrencyFailureException | org.springframework.dao.DataIntegrityViolationException e){
            return error(req,"LAYOUT_CONFLICT","仓储数据已变化或正在作业，请重新预检",null,409);
        }
    }
    private static String id(HttpServletRequest req){return String.valueOf(req.getAttribute(RequestIdFilter.ATTRIBUTE));}
    private static ResponseEntity<?> error(HttpServletRequest req,String code,String msg,Object data,int status){
        return ResponseEntity.status(status).body(new ApiResponse<>(code,msg,id(req),data));
    }
}
