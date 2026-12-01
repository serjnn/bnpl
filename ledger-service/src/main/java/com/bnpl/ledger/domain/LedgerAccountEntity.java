package com.bnpl.ledger.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.util.Objects;
import java.util.UUID;

@Entity
@Table(name = "ledger_accounts", schema = "ledger_schema")
public class LedgerAccountEntity {

    @Id
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "code", nullable = false, unique = true, updatable = false, length = 64)
    private String code;

    @Enumerated(EnumType.STRING)
    @Column(name = "type", nullable = false, updatable = false, length = 32)
    private AccountType type;

    protected LedgerAccountEntity() {
    }

    public LedgerAccountEntity(UUID id, String code, AccountType type) {
        this.id = Objects.requireNonNull(id, "id must not be null");
        this.code = Objects.requireNonNull(code, "code must not be null");
        this.type = Objects.requireNonNull(type, "type must not be null");
    }

    public UUID getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public AccountType getType() {
        return type;
    }
}
