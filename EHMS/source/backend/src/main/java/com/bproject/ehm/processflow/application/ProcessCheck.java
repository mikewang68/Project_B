package com.bproject.ehm.processflow.application;

import java.time.Instant;
import java.util.List;

/**
 * EHMS-side contract. The task reference identifies a task managed elsewhere; it is not a
 * production task, stock decision, interlock signal, or permission to operate equipment.
 */
public final class ProcessCheck {
    private ProcessCheck() {}

    public enum Line { STEEL, POWDER }
    public enum Node {
        UNLOADING_EQUIPMENT_CHECK, LOADING_EQUIPMENT_CHECK, VEHICLE_EXTERIOR_INSPECTION,
        EQUIPMENT_STATE_RECORD, SHUTDOWN_RESET_REVIEW, CLOSURE_REVIEW,
        SILO_STATE_CHECK, PROCESS_EQUIPMENT_RECORD;

        boolean belongsTo(Line line) {
            return switch (this) {
                case SILO_STATE_CHECK, PROCESS_EQUIPMENT_RECORD -> line == Line.POWDER;
                case EQUIPMENT_STATE_RECORD -> true;
                default -> line == Line.STEEL;
            };
        }
    }
    public enum Inspection { NO_DEFECT, DEFECT, INCONCLUSIVE }
    public enum Status { PENDING_REVIEW, OBSERVATION_RECORDED, EXCEPTION_RECORDED }
    public enum Reason {
        NO_ENABLED_POINTS, EVIDENCE_LIMIT_EXCEEDED, MISSING_SOURCE_DATA,
        STALE_SOURCE_DATA, CONFLICTING_SOURCE_DATA, INVALID_SOURCE_DATA, QUALITY_NOT_GOOD,
        WAREHOUSE_FACT_REQUIRED, FIELD_FEEDBACK_REQUIRED, EXTERNAL_TASK_NOT_VERIFIED, SILO_ASSET_TYPE_UNVERIFIED,
        INCONCLUSIVE_MANUAL_INSPECTION, SIMULATED_EVIDENCE, MANUAL_DEFECT_OBSERVED
    }

    /** The local command is also the seam for a future authenticated inbound translation adapter. */
    public record Submission(String requestId, Line line, Node node, String taskRef, String assetCode,
                             String vehicleRef, Inspection inspection, Instant observedAt, String note) {}

    public record Evidence(String pointCode, String componentCode, String metric, String unit, Double value,
                           String quality, String source, Instant sourceTimestamp, Instant receivedAt,
                           Instant validUntil, String provenance) {}

    /**
     * Persistable result/snapshot and future outbound translation input. The status describes only
     * the local record, not whether the downstream system can proceed. No transport is wired.
     */
    public record Result(String id, String projectId, String regionId, String requestId, Line line,
                         Node node, String taskRef, String assetCode, String vehicleRef, Status status,
                         List<Reason> reasonCodes, List<Evidence> evidence, Inspection inspection,
                         Instant observedAt, String note, Instant recordedAt, String recordedBy,
                         boolean advisoryOnly) {
        public Result {
            if (!advisoryOnly) throw new IllegalArgumentException("Process checks are advisory only");
            reasonCodes = List.copyOf(reasonCodes);
            evidence = List.copyOf(evidence);
        }
    }
}
