package com.mt.wms.stockout;

import com.mt.wms.panel.PlacementCatalog.Candidate;
import com.mt.wms.stockin.PsmsInboundException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.math.BigDecimal;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/integrations/psms/ex")
@PreAuthorize("hasAuthority('psms:exchange')")
public class PsmsExchangeController {
    static final String ID="[A-Za-z0-9_.:-]{1,64}";
    record Line(@NotBlank @Size(max=64) String companyCode,@NotBlank @Size(max=64) String ownerCode,
                @NotBlank @Size(max=64) String warehouseCode,@NotBlank @Pattern(regexp=ID) String workOrderId,
                @NotBlank @Pattern(regexp=ID) String planId,@NotBlank @Pattern(regexp=ID) String lineId,
                @NotNull @Pattern(regexp="IN|OUT") String purpose,@NotBlank @Size(max=64) String goodCode,
                @NotBlank @Size(max=64) String batchCode,@NotBlank @Size(max=128) String specification,
                @NotNull @Min(1) @Max(999999999) BigDecimal quantity,@NotBlank @Size(max=32) String unit,
                @NotBlank @Size(max=64) String stationCode,
                @Digits(integer=9,fraction=3) @Positive BigDecimal weightKg) {}
    record Reserve(@NotBlank @Pattern(regexp=ID) String reservationId,@NotBlank @Size(max=64) String locationCode,
                   @NotNull @Valid Line line){}
    record Instruction(@NotBlank @Pattern(regexp=ID) String instructionId,@Pattern(regexp=ID) String reservationId,
                       @NotBlank @Size(max=24) String plateNo,@NotBlank @Size(max=150) String requirements,
                       @NotNull @Valid Line line){}
    private final PsmsExchangeService service;
    private final PsmsEvidence evidence;
    PsmsExchangeController(PsmsExchangeService service,PsmsEvidence evidence){
        this.service=service;this.evidence=evidence;
    }
    @PostMapping("/candidates") List<Candidate> candidates(@RequestBody @Valid Line line){return service.candidates(line);}
    @PostMapping("/reservations") Object confirm(@RequestBody @Valid Reserve r){return service.reserve(r);}
    @GetMapping("/reservations/{id}") Object get(@PathVariable String id){return service.recheck(id,false);}
    @PostMapping("/reservations/{id}/recheck") Object check(@PathVariable String id){return service.recheck(id,false);}
    @PostMapping("/reservations/{id}/release") Object release(@PathVariable String id){return service.recheck(id,true);}
    @PostMapping("/outbound-orders") Object create(@RequestBody @Valid Instruction x){return service.dispatch(x);}
    @GetMapping("/outbound-orders/{id}") Object order(@PathVariable String id){return evidence.lookup("INSTRUCTION",id);}
    @GetMapping("/performance") Object lookup(@RequestParam String kind,@RequestParam String ref){
        return evidence.lookup(kind,ref);
    }
    @GetMapping("/exceptions") Object exceptions(){return evidence.exceptions();}
}
