package com.bnpl.schedule.domain;

import com.bnpl.common.enums.InstallmentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import jakarta.persistence.Version;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "installments", schema = "schedule_schema")
public class InstallmentEntity implements Persistable<UUID> {

    private static final int DEFAULT_MAX_RETRIES = 3;

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "schedule_id", nullable = false)
    private PaymentScheduleEntity schedule;

    @Column(name = "installment_number", nullable = false)
    private int installmentNumber;

    @Column(name = "amount", nullable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Column(name = "due_date", nullable = false)
    private LocalDate dueDate;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private InstallmentStatus status;

    @Column(name = "processing_started_at")
    private Instant processingStartedAt;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "max_retries", nullable = false)
    private int maxRetries;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Version
    @Column(name = "version", nullable = false)
    private Long version;

    @Transient
    private boolean newEntity = true;

    protected InstallmentEntity() {
        this.newEntity = false;
    }

    public InstallmentEntity(UUID id,
                             int installmentNumber,
                             BigDecimal amount,
                             LocalDate dueDate,
                             InstallmentStatus status) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.installmentNumber = installmentNumber;
        this.amount = Objects.requireNonNull(amount, "amount must not be null");
        this.dueDate = Objects.requireNonNull(dueDate, "dueDate must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.retryCount = 0;
        this.maxRetries = DEFAULT_MAX_RETRIES;
        this.version = 0L;
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public UUID getId() {
        return id;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    public void setSchedule(PaymentScheduleEntity schedule) {
        this.schedule = schedule;
    }

    public void markProcessing() {
        markProcessing(Instant.now());
    }

    public void markProcessing(Instant now) {
        this.status = InstallmentStatus.PROCESSING;
        this.processingStartedAt = now;
        this.nextRetryAt = null;
        this.updatedAt = now;
    }

    public void markPaid() {
        markPaid(Instant.now());
    }

    public void markPaid(Instant now) {
        this.status = InstallmentStatus.PAID;
        this.processingStartedAt = null;
        this.nextRetryAt = null;
        this.updatedAt = now;
    }

    /**
     * Records a payment failure according to BNPL dunning policy (+1d, +3d, +7d in GRACE_PERIOD
     * before transitioning to OVERDUE). Never corrupts an already PAID installment.
     *
     * @return true if the installment transitioned to terminal OVERDUE; false if moved to GRACE_PERIOD or ignored
     */
    public boolean recordPaymentFailure(Instant now) {
        if (this.status == InstallmentStatus.PAID) {
            return false;
        }
        this.processingStartedAt = null;
        this.retryCount = this.retryCount + 1;
        this.updatedAt = now;

        if (this.retryCount >= this.maxRetries) {
            this.status = InstallmentStatus.OVERDUE;
            this.nextRetryAt = null;
            return true;
        }

        long dunningDays = switch (this.retryCount) {
            case 1 -> 1L;
            case 2 -> 3L;
            default -> 7L;
        };
        this.status = InstallmentStatus.GRACE_PERIOD;
        this.nextRetryAt = now.plus(Duration.ofDays(dunningDays));
        return false;
    }

    public void recoverStuckProcessing(Instant now) {
        if (this.status != InstallmentStatus.PROCESSING) {
            return;
        }
        this.status = InstallmentStatus.GRACE_PERIOD;
        this.processingStartedAt = null;
        this.nextRetryAt = now;
        this.updatedAt = now;
    }

    public void markOverdue() {
        if (this.status != InstallmentStatus.PAID) {
            this.status = InstallmentStatus.OVERDUE;
            this.processingStartedAt = null;
            this.nextRetryAt = null;
        }
    }

    public void markGracePeriod() {
        if (this.status != InstallmentStatus.PAID) {
            this.status = InstallmentStatus.GRACE_PERIOD;
        }
    }

    public void setRetryCountForTest(int retryCount) {
        this.retryCount = retryCount;
    }

    public PaymentScheduleEntity getSchedule() {
        return schedule;
    }

    public int getInstallmentNumber() {
        return installmentNumber;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public LocalDate getDueDate() {
        return dueDate;
    }

    public InstallmentStatus getStatus() {
        return status;
    }

    public Instant getProcessingStartedAt() {
        return processingStartedAt;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public Instant getNextRetryAt() {
        return nextRetryAt;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public Instant getUpdatedAt() {
        return updatedAt;
    }

    public Long getVersion() {
        return version;
    }
}
