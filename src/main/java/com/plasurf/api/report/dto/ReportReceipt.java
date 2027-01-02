package com.plasurf.api.report.dto;

import java.time.Instant;
import java.util.UUID;

/** 근거: plasurf-docs openapi member/reports.yaml ReportReceipt */
public record ReportReceipt(UUID id, Instant createdAt, boolean alreadyReported) {
}
