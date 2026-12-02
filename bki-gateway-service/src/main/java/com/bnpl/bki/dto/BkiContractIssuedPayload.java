package com.bnpl.bki.dto;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

/**
 * PCI-free 218-FZ projection of ORDER_AUTHORIZED (never stores cardToken or cardMask in bki_schema).
 */
public record BkiContractIssuedPayload(
        UUID orderId,
        UUID userId,
        BigDecimal totalAmount,
        String currency,
        Instant createdAt
) {}
