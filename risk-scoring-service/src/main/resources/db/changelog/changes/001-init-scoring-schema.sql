--liquibase formatted sql

--changeset bnpl:001-create-scoring-decisions
CREATE TABLE IF NOT EXISTS scoring_decisions (
    id UUID PRIMARY KEY,
    order_id UUID NOT NULL UNIQUE,
    user_id UUID NOT NULL,
    order_amount NUMERIC(19, 2) NOT NULL,
    track VARCHAR(32) NOT NULL,
    pdn_ratio NUMERIC(5, 2),
    score INT NOT NULL,
    decision VARCHAR(32) NOT NULL,
    rejection_reason VARCHAR(255),
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_scoring_decisions_user_id ON scoring_decisions (user_id);

--changeset bnpl:002-create-card-stop-list
CREATE TABLE IF NOT EXISTS card_stop_list (
    card_blind_hash VARCHAR(64) PRIMARY KEY,
    reason VARCHAR(255) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
