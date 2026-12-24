-- Pieces academiques : 1 par heure de jeu pour chaque eleve d'une Academie ; rachetees par la banque.
CREATE TABLE academy_playtime (
    player_uuid TEXT PRIMARY KEY REFERENCES players(uuid),
    minutes     INTEGER NOT NULL DEFAULT 0,
    coins_total INTEGER NOT NULL DEFAULT 0,
    updated_at  INTEGER NOT NULL
);

CREATE TABLE academy_coin_buybacks (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    bank_id    INTEGER NOT NULL REFERENCES companies(id),
    banker     TEXT NOT NULL,
    coins      INTEGER NOT NULL CHECK (coins > 0),
    amount     INTEGER NOT NULL CHECK (amount > 0),
    tx_uuid    TEXT NOT NULL,
    created_at INTEGER NOT NULL
);
