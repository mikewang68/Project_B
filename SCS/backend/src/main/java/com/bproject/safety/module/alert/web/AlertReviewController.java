package com.bproject.safety.module.alert.web;

import com.bproject.safety.module.alert.repository.AlertQuery;
import com.bproject.safety.module.alert.service.AlertReviewService;
import com.bproject.safety.module.alert.service.AlertReviewService.ReviewPack;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/alerts")
public class AlertReviewController {
    private final AlertReviewService service;

    public AlertReviewController(AlertReviewService service) {
        this.service = service;
    }

    @GetMapping(value = "/export", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<byte[]> export(@RequestParam Map<String, String> filters) {
        return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=alert-ledger.csv")
                .body(service.export(AlertQuery.fromParameters(filters, null, null)));
    }

    @GetMapping("/{id}/review-pack")
    public ReviewPack review(@PathVariable String id) {
        return service.review(id);
    }
}
