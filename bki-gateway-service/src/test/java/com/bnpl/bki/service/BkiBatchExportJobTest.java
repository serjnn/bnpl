package com.bnpl.bki.service;

import com.bnpl.bki.client.CustomerProfileClient;
import com.bnpl.bki.config.BkiProperties;
import com.bnpl.bki.domain.BkiEventType;
import com.bnpl.bki.domain.BkiExportQueueEntity;
import com.bnpl.bki.domain.ExportStatus;
import com.bnpl.bki.dto.BkiExportRunResponse;
import com.bnpl.bki.dto.CustomerPiiResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BkiBatchExportJobTest {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    @Mock
    private BkiQueueTransactionService queueTransactionService;

    @Mock
    private CustomerProfileClient customerProfileClient;

    private BkiBatchExportJob batchExportJob;

    @BeforeEach
    void setUp() {
        BkiProperties properties = new BkiProperties(
                "http://localhost:8085",
                "0 0 3 * * ?",
                2,
                3000,
                "gost_secret_test",
                5,
                60L
        );
        GostXmlExportBuilder xmlBuilder = new GostXmlExportBuilder(properties, FIXED_CLOCK);
        batchExportJob = new BkiBatchExportJob(
                queueTransactionService, customerProfileClient, xmlBuilder, properties, FIXED_CLOCK);
    }

    @Test
    void shouldExportPendingQueueViaKeysetBatchAndDeduplicateUserPiiCalls() {
        UUID user1 = UUID.randomUUID();
        UUID user2 = UUID.randomUUID();
        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000002");
        Instant now = FIXED_CLOCK.instant();

        BkiExportQueueEntity item1 = new BkiExportQueueEntity(
                id1, UUID.randomUUID(), user1, BkiEventType.CONTRACT_CLOSED, "{}", ExportStatus.PENDING, now);
        BkiExportQueueEntity item2 = new BkiExportQueueEntity(
                id2, UUID.randomUUID(), user2, BkiEventType.OVERDUE, "{}", ExportStatus.PENDING, now);

        when(queueTransactionService.fetchDuePendingBatch(null, now, 2)).thenReturn(List.of(item1, item2));
        when(queueTransactionService.fetchDuePendingBatch(id2, now, 2)).thenReturn(Collections.emptyList());

        CustomerPiiResponse pii1 = new CustomerPiiResponse(
                user1, "Ivan Ivanov", "4510123456", "12345678901", "770123456789",
                "+79991112233", "+7999***2233", LocalDate.of(1990, 1, 1),
                "Moscow", new BigDecimal("100000.00"), now
        );
        when(customerProfileClient.fetchCustomerPiiBatch(List.of(user1, user2)))
                .thenReturn(Map.of(user1, pii1));

        BkiExportRunResponse response = batchExportJob.executeBatchExport();

        assertThat(response.exportedCount()).isEqualTo(1);
        assertThat(response.failedCount()).isEqualTo(1);
        assertThat(response.generatedPackages()).hasSize(1);
        assertThat(response.generatedPackages().get(0)).contains("218FZ_XML_PACKAGE", "+7999***2233");

        verify(queueTransactionService).markExported(eq(id1), any(UUID.class), any(String.class), eq(now));
        verify(queueTransactionService).recordExportFailure(eq(id2), any(String.class));
    }

    @Test
    void shouldRecordFailureAcrossBatchWhenPiiVaultThrowsTransientError() {
        UUID user1 = UUID.randomUUID();
        UUID id1 = UUID.fromString("00000000-0000-0000-0000-000000000011");
        UUID id2 = UUID.fromString("00000000-0000-0000-0000-000000000012");
        Instant now = FIXED_CLOCK.instant();

        BkiExportQueueEntity item1 = new BkiExportQueueEntity(
                id1, UUID.randomUUID(), user1, BkiEventType.CONTRACT_ISSUED, "{}", ExportStatus.PENDING, now);
        BkiExportQueueEntity item2 = new BkiExportQueueEntity(
                id2, UUID.randomUUID(), user1, BkiEventType.INSTALLMENT_PAID, "{}", ExportStatus.PENDING, now);

        when(queueTransactionService.fetchDuePendingBatch(null, now, 2)).thenReturn(List.of(item1, item2));
        when(queueTransactionService.fetchDuePendingBatch(id2, now, 2)).thenReturn(Collections.emptyList());
        when(customerProfileClient.fetchCustomerPiiBatch(List.of(user1)))
                .thenThrow(new IllegalStateException("PII Vault timeout"));

        BkiExportRunResponse response = batchExportJob.executeBatchExport();

        assertThat(response.exportedCount()).isEqualTo(0);
        assertThat(response.failedCount()).isEqualTo(2);
        verify(customerProfileClient).fetchCustomerPiiBatch(List.of(user1));
        verify(queueTransactionService).recordExportFailure(id1, "PII Vault timeout");
        verify(queueTransactionService).recordExportFailure(id2, "PII Vault timeout");
    }
}
