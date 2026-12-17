package com.bproject.safety.module.alert.model;

import java.time.OffsetDateTime;

/** Reference to a photo stored by SCS, with audit fields set by the service. */
public record AlertPhoto(String id, String name, String contentType, long size, String uploaderId,
                         String uploadedBy, OffsetDateTime uploadedAt) {}
