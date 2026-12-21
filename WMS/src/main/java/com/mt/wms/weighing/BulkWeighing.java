package com.mt.wms.weighing;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PastOrPresent;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

public final class BulkWeighing {
    private BulkWeighing() {}

    public enum Direction { INBOUND, OUTBOUND }

    public record Ticket(@NotBlank @Pattern(regexp="[A-Za-z0-9_.-]{1,64}") String sourceCode,
                         @NotBlank @Size(max=80) String ticketNo,
                         @NotBlank @Size(max=64) String vehicleRef,
                         @NotNull @PastOrPresent OffsetDateTime measuredAt,
                         @NotNull @Positive @Digits(integer=9, fraction=0) BigDecimal grossKg,
                         @NotNull @Positive @Digits(integer=9, fraction=0) BigDecimal tareKg,
                         @NotNull @Positive Long lineId,
                         @NotBlank @Size(max=64) String locationCode) {}

    public record Posting(String sourceCode, String ticketNo, String vehicleRef, OffsetDateTime measuredAt,
                          int grossKg, int tareKg, long lineId, String locationCode, BigDecimal netTonnes,
                          String operationCode, OffsetDateTime confirmedAt) {}

    public record OrderWeighing(List<String> authorizedSources, List<Posting> postings) {}
}
