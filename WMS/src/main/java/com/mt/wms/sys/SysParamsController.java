package com.mt.wms.sys;

import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.auth.WmsPrincipal;
import com.mt.wms.auth.sso.WmsCentralScope;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
public class SysParamsController {
    private final SysClient client;
    SysParamsController(SysClient client){this.client=client;}
    @GetMapping("/api/v1/panels/sys-params")
    @PreAuthorize("hasAuthority('inventory:read')")
    public ApiResponse<View> read(HttpServletRequest req,@AuthenticationPrincipal WmsPrincipal user){
        boolean admin=user!=null&&!user.readOnly()&&user.permissions().contains("master:write")
                &&WmsCentralScope.layoutAdmin(WmsCentralScope.current(req));
        return ApiResponse.ok(new View(client.params(),admin),String.valueOf(req.getAttribute(RequestIdFilter.ATTRIBUTE)));
    }
    public record View(@JsonUnwrapped SysClient.Params params,boolean layoutAdmin){}
}
