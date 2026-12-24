package com.mt.wms.dts;

import com.mt.wms.common.api.ApiResponse;
import com.mt.wms.common.web.RequestIdFilter;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** WMS-EX02 / SYS-I-11 read-only inventory balance snapshot endpoint for DTS. */
@RestController
@RequestMapping("/api/v1/integrations/dts")
public class DtsInventoryController {
    private static final Pattern SCOPE_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    private static final Pattern LOCATION_CODE = Pattern.compile("^[A-Za-z0-9_.:-]{1,64}$");
    private static final int MAX_LOCATION_FILTERS = 200;

    private final DtsInventoryService service;

    DtsInventoryController(DtsInventoryService service) {
        this.service = service;
    }

    @GetMapping("/inventory-balances")
    @PreAuthorize("hasAuthority('" + DtsSecurityConfiguration.AUTHORITY_READ + "')")
    public ResponseEntity<?> inventoryBalances(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "project_id", required = false) String projectIdSnake,
            @RequestParam(name = "regionId", required = false) String regionId,
            @RequestParam(name = "region_id", required = false) String regionIdSnake,
            @RequestParam(name = "locationCodes", required = false) String locationCodes,
            @RequestParam(name = "location_codes", required = false) String locationCodesSnake,
            @RequestParam(name = "includeZero", required = false) Boolean includeZero,
            @RequestParam(name = "include_zero", required = false) Boolean includeZeroSnake,
            HttpServletRequest request) {
        String rid = requestId(request);
        String resolvedProject = firstNonBlank(projectId, projectIdSnake);
        String resolvedRegion = firstNonBlank(regionId, regionIdSnake);
        if (!validScope(resolvedProject) || !validScope(resolvedRegion)) {
            return ResponseEntity.badRequest().body(ApiResponse.error(
                    "DTS_INVALID_QUERY", "projectId 与 regionId 均为必填且仅允许字母、数字、下划线和连字符", rid));
        }
        String rawLocations = firstNonBlank(locationCodes, locationCodesSnake);
        List<String> parsedLocations = parseLocations(rawLocations);
        if (parsedLocations == null) {
            return ResponseEntity.badRequest().body(ApiResponse.error(
                    "DTS_INVALID_QUERY", "locationCodes 格式非法或超过 200 个上限", rid));
        }
        boolean resolvedIncludeZero = includeZero != null ? includeZero
                : (includeZeroSnake != null ? includeZeroSnake : true);

        var items = service.balances(resolvedProject, resolvedRegion, parsedLocations, resolvedIncludeZero);
        return ResponseEntity.ok(ApiResponse.ok(items, rid));
    }

    private static boolean validScope(String value) {
        return value != null && SCOPE_ID.matcher(value).matches();
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        if (b != null && !b.isBlank()) return b.trim();
        return null;
    }

    private static List<String> parseLocations(String raw) {
        if (raw == null || raw.isBlank()) return List.of();
        List<String> list = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .distinct()
                .toList();
        if (list.size() > MAX_LOCATION_FILTERS) return null;
        for (String code : list) {
            if (!LOCATION_CODE.matcher(code).matches()) return null;
        }
        return list;
    }

    private static String requestId(HttpServletRequest request) {
        Object attr = request.getAttribute(RequestIdFilter.ATTRIBUTE);
        return attr == null ? UUID.randomUUID().toString() : attr.toString();
    }
}
