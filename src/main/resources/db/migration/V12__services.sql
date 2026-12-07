-- V12 : demandes de service. Une entreprise demande des blocs (bloc + quantite) contre une recompense ;
-- un joueur accepte, apporte les blocs au patron, le patron valide : virement de l'entreprise vers le joueur.
CREATE TABLE service_requests (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id  INTEGER NOT NULL REFERENCES companies(id),
    block_id    TEXT NOT NULL,
    block_label TEXT NOT NULL,
    qty         INTEGER NOT NULL CHECK (qty > 0),
    reward      INTEGER NOT NULL CHECK (reward > 0),
    note        TEXT NOT NULL DEFAULT '',
    status      TEXT NOT NULL CHECK (status IN ('OPEN','ACCEPTED','PAID','CANCELLED')),
    created_by  TEXT NOT NULL REFERENCES players(uuid),
    worker_uuid TEXT REFERENCES players(uuid),
    created_at  INTEGER NOT NULL,
    accepted_at INTEGER,
    closed_at   INTEGER,
    paid_tx_id  INTEGER REFERENCES transactions(id)
);
CREATE INDEX ix_service_company ON service_requests(company_id, status);
CREATE INDEX ix_service_worker ON service_requests(worker_uuid, status);
CREATE INDEX ix_service_open ON service_requests(status, id)
