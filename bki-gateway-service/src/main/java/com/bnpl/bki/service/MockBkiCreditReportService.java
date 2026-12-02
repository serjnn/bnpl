package com.bnpl.bki.service;

import com.bnpl.bki.dto.CreditReportRequest;
import com.bnpl.bki.dto.CreditReportResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

@Service
public class MockBkiCreditReportService {

    private static final Logger log = LoggerFactory.getLogger(MockBkiCreditReportService.class);

    private final Clock clock;

    public MockBkiCreditReportService(Clock clock) {
        this.clock = clock;
    }

    /**
     * Generates deterministic mock 218-FZ credit bureau reports based on passport suffix
     * to allow reproducible PDN testing without leaking raw passport values to logs.
     */
    public CreditReportResponse generateCreditReport(CreditReportRequest request) {
        String normalized = request.passportNumber().replaceAll("[\\s-]", "");
        String suffix = normalized.length() >= 4
                ? normalized.substring(normalized.length() - 4)
                : normalized;

        BigDecimal monthlyObligations;
        int creditScore;
        int activeLoansCount;
        int overdueCount;

        switch (suffix) {
            case "9999" -> {
                monthlyObligations = new BigDecimal("90000.00");
                creditScore = 480;
                activeLoansCount = 5;
                overdueCount = 2;
            }
            case "8888" -> {
                monthlyObligations = new BigDecimal("60000.00");
                creditScore = 610;
                activeLoansCount = 3;
                overdueCount = 0;
            }
            case "7777" -> {
                monthlyObligations = new BigDecimal("35000.00");
                creditScore = 420;
                activeLoansCount = 2;
                overdueCount = 1;
            }
            default -> {
                monthlyObligations = new BigDecimal("15000.00");
                creditScore = 760;
                activeLoansCount = 1;
                overdueCount = 0;
            }
        }

        log.info("Generated mock BKI report for userId={}, monthlyObligations={}, creditScore={}, overdueCount={}",
                request.userId(), monthlyObligations, creditScore, overdueCount);

        return new CreditReportResponse(
                UUID.randomUUID(),
                request.userId(),
                "NBKI_MOCK_218FZ",
                monthlyObligations,
                creditScore,
                activeLoansCount,
                overdueCount,
                Instant.now(clock)
        );
    }
}
