package com.bnpl.ledger.domain;

import com.bnpl.common.money.InstallmentPlanCalculator;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.OneToMany;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreRemove;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "journal_entries", schema = "ledger_schema")
public class JournalEntryEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "reference_id", nullable = false, updatable = false)
    private UUID referenceId;

    @Column(name = "event_type", nullable = false, updatable = false, length = 64)
    private String eventType;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, updatable = false, length = 32)
    private EntryStatus status;

    @Column(name = "reversed_entry_id", unique = true, updatable = false)
    private UUID reversedEntryId;

    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @OneToMany(mappedBy = "journalEntry", cascade = CascadeType.ALL, fetch = FetchType.LAZY)
    private List<LedgerLineEntity> lines = new ArrayList<>();

    @Transient
    private boolean newEntity = true;

    protected JournalEntryEntity() {
        this.newEntity = false;
    }

    public JournalEntryEntity(UUID id,
                              UUID referenceId,
                              String eventType,
                              EntryStatus status,
                              Instant createdAt) {
        this(id, referenceId, eventType, status, null, InstallmentPlanCalculator.DEFAULT_CURRENCY, createdAt);
    }

    public JournalEntryEntity(UUID id,
                              UUID referenceId,
                              String eventType,
                              EntryStatus status,
                              UUID reversedEntryId,
                              String currency,
                              Instant createdAt) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.referenceId = Objects.requireNonNull(referenceId, "referenceId must not be null");
        this.eventType = Objects.requireNonNull(eventType, "eventType must not be null");
        this.status = Objects.requireNonNull(status, "status must not be null");
        this.reversedEntryId = reversedEntryId;
        this.currency = Objects.requireNonNull(currency, "currency must not be null");
        this.createdAt = Objects.requireNonNull(createdAt, "createdAt must not be null");
    }

    public void addLine(LedgerLineEntity line) {
        Objects.requireNonNull(line, "line must not be null");
        line.assignJournalEntry(this);
        this.lines.add(line);
    }

    /**
     * Enforces the fundamental double-entry bookkeeping invariant prior to persistence.
     */
    @PrePersist
    public void validateDoubleEntryInvariant() {
        if (lines == null || lines.isEmpty()) {
            throw new UnbalancedJournalEntryException("JournalEntry " + id + " must contain at least two ledger lines");
        }

        BigDecimal debitSum = BigDecimal.ZERO;
        BigDecimal creditSum = BigDecimal.ZERO;

        for (LedgerLineEntity line : lines) {
            BigDecimal amount = line.getAmount();
            if (amount == null || amount.compareTo(BigDecimal.ZERO) <= 0) {
                throw new UnbalancedJournalEntryException(
                        "LedgerLine amount must be strictly positive, got: " + amount);
            }
            if (line.getDirection() == LineDirection.DEBIT) {
                debitSum = debitSum.add(amount);
            } else if (line.getDirection() == LineDirection.CREDIT) {
                creditSum = creditSum.add(amount);
            } else {
                throw new UnbalancedJournalEntryException("Unknown line direction: " + line.getDirection());
            }
        }

        if (debitSum.compareTo(BigDecimal.ZERO) <= 0 || debitSum.compareTo(creditSum) != 0) {
            throw new UnbalancedJournalEntryException(
                    "Unbalanced JournalEntry " + id + ": sum(DEBIT)=" + debitSum + " != sum(CREDIT)=" + creditSum);
        }
    }

    @PreUpdate
    public void preventUpdate() {
        throw new ImmutableLedgerException("journal_entries is append-only; updates are forbidden for entry " + id);
    }

    @PreRemove
    public void preventDelete() {
        throw new ImmutableLedgerException("journal_entries is append-only; deletes are forbidden for entry " + id);
    }

    @PostPersist
    @PostLoad
    void markNotNew() {
        this.newEntity = false;
    }

    @Override
    public boolean isNew() {
        return newEntity;
    }

    @Override
    public UUID getId() {
        return id;
    }

    public UUID getReferenceId() {
        return referenceId;
    }

    public String getEventType() {
        return eventType;
    }

    public EntryStatus getStatus() {
        return status;
    }

    public UUID getReversedEntryId() {
        return reversedEntryId;
    }

    public String getCurrency() {
        return currency;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public List<LedgerLineEntity> getLines() {
        return Collections.unmodifiableList(lines);
    }
}
