package com.mt.wms.sys;

import com.mt.wms.common.api.ApiResponse;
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
    public ApiResponse<SysClient.Params> read(HttpServletRequest req){
        return ApiResponse.ok(client.params(),String.valueOf(req.getAttribute(RequestIdFilter.ATTRIBUTE)));
    }
}
