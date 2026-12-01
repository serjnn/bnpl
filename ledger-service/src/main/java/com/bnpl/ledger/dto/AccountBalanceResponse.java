package com.bnpl.ledger.dto;

import com.bnpl.ledger.domain.AccountType;

import java.math.BigDecimal;

public record AccountBalanceResponse(
        String code,
        AccountType type,
        BigDecimal totalDebit,
        BigDecimal totalCredit
) {}
