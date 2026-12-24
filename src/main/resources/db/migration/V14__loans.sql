-- Prets de la banque (emblème BAN) aux joueurs : offre acceptee par le joueur, remboursement preleve chaque jour,
-- reprise automatique du reste du si le joueur n'est plus whitelist.
CREATE TABLE loans (
    id             INTEGER PRIMARY KEY AUTOINCREMENT,
    bank_id        INTEGER NOT NULL REFERENCES companies(id),
    player_uuid    TEXT NOT NULL REFERENCES players(uuid),
    principal      INTEGER NOT NULL CHECK (principal > 0),
    rate_bp        INTEGER NOT NULL CHECK (rate_bp >= 0 AND rate_bp <= 10000),
    days           INTEGER NOT NULL CHECK (days > 0),
    total_due      INTEGER NOT NULL CHECK (total_due >= principal),
    daily_amount   INTEGER NOT NULL CHECK (daily_amount > 0),
    repaid         INTEGER NOT NULL DEFAULT 0 CHECK (repaid >= 0),
    status         TEXT NOT NULL CHECK (status IN ('OFFER','ACTIVE','REPAID','RECOVERED','CANCELLED','REFUSED')),
    risk_score     INTEGER NOT NULL DEFAULT 0,
    missed_days    INTEGER NOT NULL DEFAULT 0,
    last_day       INTEGER,
    unlisted_since INTEGER,
    loss           INTEGER NOT NULL DEFAULT 0,
    created_by     TEXT NOT NULL,
    created_at     INTEGER NOT NULL,
    accepted_at    INTEGER,
    closed_at      INTEGER
);
CREATE INDEX ix_loans_player ON loans(player_uuid, status);
CREATE INDEX ix_loans_bank ON loans(bank_id, status);

CREATE TABLE loan_entries (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    loan_id    INTEGER NOT NULL REFERENCES loans(id),
    kind       TEXT NOT NULL CHECK (kind IN ('DISBURSE','PAYMENT','MISSED','EARLY','RECOVERY','LOSS')),
    amount     INTEGER NOT NULL,
    note       TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL
);
CREATE INDEX ix_loan_entries_loan ON loan_entries(loan_id, id);
