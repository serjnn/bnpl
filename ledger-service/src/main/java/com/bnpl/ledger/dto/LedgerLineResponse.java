package com.bnpl.ledger.dto;

import com.bnpl.ledger.domain.LineDirection;

import java.math.BigDecimal;
import java.util.UUID;

public record LedgerLineResponse(
        UUID id,
        String accountCode,
        LineDirection direction,
        BigDecimal amount
) {}
