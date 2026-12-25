package com.bproject.safety.module.alert.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * 现场处置结果，字段与前端 TreatmentResult 对齐。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TreatmentRecord(List<String> measures, String result, String attachment,
                              String note, String submitTime, String handler,
                              List<AlertPhoto> photos, java.time.OffsetDateTime submittedAt) {
    public TreatmentRecord(List<String> measures, String result, String attachment, String note,
                           String submitTime, String handler) {
        this(measures, result, attachment, note, submitTime, handler, List.of(), null);
    }

    public TreatmentRecord(List<String> measures, String result, String attachment, String note,
                           String submitTime, String handler, List<AlertPhoto> photos) {
        this(measures, result, attachment, note, submitTime, handler, photos, null);
    }

    public TreatmentRecord {
        photos = photos == null ? List.of() : List.copyOf(photos);
    }
}
