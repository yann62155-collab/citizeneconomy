-- Maisons louees par les agents immobiliers (embleme IMM). Zone et porte posees par un admin (baton d'arpenteur).
CREATE TABLE houses (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    name        TEXT NOT NULL,
    dim         TEXT NOT NULL,
    x1 INTEGER NOT NULL, y1 INTEGER NOT NULL, z1 INTEGER NOT NULL,
    x2 INTEGER NOT NULL, y2 INTEGER NOT NULL, z2 INTEGER NOT NULL,
    door_x INTEGER NOT NULL, door_y INTEGER NOT NULL, door_z INTEGER NOT NULL,
    status      TEXT NOT NULL DEFAULT 'FREE' CHECK (status IN ('FREE','OFFER','RENTED')),
    agency_id   INTEGER REFERENCES companies(id),
    tenant_uuid TEXT REFERENCES players(uuid),
    rent        INTEGER NOT NULL DEFAULT 0,
    offer_at    INTEGER,
    since       INTEGER,
    paid_until  INTEGER,
    created_by  TEXT NOT NULL,
    created_at  INTEGER NOT NULL,
    deleted_at  INTEGER
);
CREATE INDEX ix_houses_tenant ON houses(tenant_uuid, status);

CREATE TABLE house_payments (
    id         INTEGER PRIMARY KEY AUTOINCREMENT,
    house_id   INTEGER NOT NULL REFERENCES houses(id),
    tenant     TEXT NOT NULL,
    agency_id  INTEGER NOT NULL,
    amount     INTEGER NOT NULL,
    status     TEXT NOT NULL CHECK (status IN ('PAID','FAILED','ENDED')),
    note       TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL
);
CREATE INDEX ix_house_payments_house ON house_payments(house_id, id);

-- Blocs poses par le locataire : lui seul peut les casser (la batisse de la maison reste intouchable).
CREATE TABLE house_blocks (
    house_id INTEGER NOT NULL REFERENCES houses(id),
    x INTEGER NOT NULL, y INTEGER NOT NULL, z INTEGER NOT NULL,
    PRIMARY KEY (house_id, x, y, z)
);

-- Avis importants (maisons, prets, grades) aussi envoyes en lettre scellee par hibou (mod Hibou Postal).
CREATE TABLE notification_owls (
    notification_id INTEGER PRIMARY KEY REFERENCES notifications(id),
    sent_at         INTEGER NOT NULL
);
