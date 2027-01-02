package com.plasurf.api.auth.dto;

import java.time.Instant;

/** 근거: plasurf-docs design/api/openapi/member/account-recovery.yaml WithdrawalStatus { recoveryDeadline } */
public record WithdrawalStatusResponse(Instant recoveryDeadline) {
}
