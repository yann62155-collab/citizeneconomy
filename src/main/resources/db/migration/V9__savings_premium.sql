-- Comptes Premium (sans plafond), Livret A (plafonne, rendement verse par le tresor royal) et droit d'ouvrir les comptes de la banque.
CREATE TABLE premium_accounts (
    player_uuid TEXT PRIMARY KEY REFERENCES players(uuid),
    since       INTEGER NOT NULL,
    granted_by  TEXT NOT NULL,
    price       INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE savings_accounts (
    player_uuid TEXT PRIMARY KEY REFERENCES players(uuid),
    balance     INTEGER NOT NULL DEFAULT 0 CHECK (balance >= 0),
    opened_by   TEXT NOT NULL,
    opened_at   INTEGER NOT NULL
);

CREATE TABLE savings_entries (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    player_uuid   TEXT NOT NULL,
    kind          TEXT NOT NULL CHECK (kind IN ('DEPOSIT','WITHDRAW','INTEREST')),
    delta         INTEGER NOT NULL CHECK (delta <> 0),
    balance_after INTEGER NOT NULL CHECK (balance_after >= 0),
    note          TEXT NOT NULL DEFAULT '',
    created_at    INTEGER NOT NULL
);
CREATE INDEX ix_savings_entries_player ON savings_entries(player_uuid, id);

-- Permission « Ouvrir les comptes » (bit 11) : donnee d'office aux gerants
UPDATE employees SET permissions = permissions | 2048 WHERE role = 'MANAGER';
