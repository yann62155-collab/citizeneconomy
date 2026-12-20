-- V13 : Academie (entreprises a l'embleme ACA). Maisons (3 au plus), eleves, points de maison et parchemins.
CREATE TABLE academy_houses (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id  INTEGER NOT NULL REFERENCES companies(id),
    name        TEXT NOT NULL,
    color       TEXT NOT NULL DEFAULT '#C9A24A',
    points      INTEGER NOT NULL DEFAULT 0,
    created_by  TEXT NOT NULL,
    created_at  INTEGER NOT NULL,
    deleted_at  INTEGER
);
CREATE INDEX ix_academy_houses_company ON academy_houses(company_id, deleted_at);
CREATE TABLE academy_students (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id  INTEGER NOT NULL REFERENCES companies(id),
    player_uuid TEXT NOT NULL REFERENCES players(uuid),
    house_id    INTEGER REFERENCES academy_houses(id),
    points      INTEGER NOT NULL DEFAULT 0,
    parchemins  INTEGER NOT NULL DEFAULT 0,
    added_by    TEXT NOT NULL,
    added_at    INTEGER NOT NULL,
    removed_at  INTEGER
);
CREATE INDEX ix_academy_students_company ON academy_students(company_id, removed_at);
CREATE INDEX ix_academy_students_player ON academy_students(player_uuid, removed_at);
CREATE TABLE academy_log (
    id           INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id   INTEGER NOT NULL REFERENCES companies(id),
    house_id     INTEGER,
    student_uuid TEXT,
    actor_uuid   TEXT NOT NULL,
    kind         TEXT NOT NULL,
    amount       INTEGER NOT NULL DEFAULT 0,
    reason       TEXT NOT NULL DEFAULT '',
    at           INTEGER NOT NULL
);
CREATE INDEX ix_academy_log_company ON academy_log(company_id, at);
