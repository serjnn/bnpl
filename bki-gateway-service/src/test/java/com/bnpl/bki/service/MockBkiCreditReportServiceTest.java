package com.bnpl.bki.service;

import com.bnpl.bki.dto.CreditReportRequest;
import com.bnpl.bki.dto.CreditReportResponse;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class MockBkiCreditReportServiceTest {

    private final MockBkiCreditReportService service = new MockBkiCreditReportService(
            Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC));

    @Test
    void shouldReturnDeterministicObligationsByPassportSuffix() {
        UUID userId = UUID.randomUUID();

        CreditReportResponse highRisk = service.generateCreditReport(new CreditReportRequest(userId, "4510 9999"));
        assertThat(highRisk.totalMonthlyObligations()).isEqualByComparingTo("90000.00");
        assertThat(highRisk.overdueCount()).isEqualTo(2);

        CreditReportResponse moderateRisk = service.generateCreditReport(new CreditReportRequest(userId, "4510 8888"));
        assertThat(moderateRisk.totalMonthlyObligations()).isEqualByComparingTo("60000.00");
        assertThat(moderateRisk.overdueCount()).isEqualTo(0);

        CreditReportResponse clean = service.generateCreditReport(new CreditReportRequest(userId, "4510 123456"));
        assertThat(clean.totalMonthlyObligations()).isEqualByComparingTo("15000.00");
        assertThat(clean.creditScore()).isEqualTo(760);
    }
}
