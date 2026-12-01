package com.bnpl.ledger.domain;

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
import jakarta.persistence.PreRemove;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import org.springframework.data.domain.Persistable;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "ledger_lines", schema = "ledger_schema")
public class LedgerLineEntity implements Persistable<UUID> {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "journal_entry_id", nullable = false, updatable = false)
    private JournalEntryEntity journalEntry;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "account_id", nullable = false, updatable = false)
    private LedgerAccountEntity account;

    @Enumerated(EnumType.STRING)
    @Column(name = "direction", nullable = false, updatable = false, length = 16)
    private LineDirection direction;

    @Column(name = "amount", nullable = false, updatable = false, precision = 19, scale = 2)
    private BigDecimal amount;

    @Transient
    private boolean newEntity = true;

    protected LedgerLineEntity() {
        this.newEntity = false;
    }

    public LedgerLineEntity(UUID id,
                            LedgerAccountEntity account,
                            LineDirection direction,
                            BigDecimal amount) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.account = Objects.requireNonNull(account, "account must not be null");
        this.direction = Objects.requireNonNull(direction, "direction must not be null");
        this.amount = Objects.requireNonNull(amount, "amount must not be null");
    }

    void assignJournalEntry(JournalEntryEntity journalEntry) {
        this.journalEntry = journalEntry;
    }

    @PreUpdate
    public void preventUpdate() {
        // FINTECH-CRITICAL: Append-only ledger guard blocks modification of individual posting lines.
        throw new ImmutableLedgerException("ledger_lines is append-only; updates are forbidden for line " + id);
    }

    @PreRemove
    public void preventDelete() {
        // FINTECH-CRITICAL: Append-only ledger guard blocks deletion of individual posting lines.
        throw new ImmutableLedgerException("ledger_lines is append-only; deletes are forbidden for line " + id);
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

    public JournalEntryEntity getJournalEntry() {
        return journalEntry;
    }

    public LedgerAccountEntity getAccount() {
        return account;
    }

    public LineDirection getDirection() {
        return direction;
    }

    public BigDecimal getAmount() {
        return amount;
    }
}
