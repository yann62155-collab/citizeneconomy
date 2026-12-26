-- Robes de l'Academie : robe voulue (grise, renard, hibou, cerf) et derniere robe remise au joueur.
CREATE TABLE academy_robes (
    player_uuid TEXT PRIMARY KEY REFERENCES players(uuid),
    wanted      TEXT NOT NULL,
    given       TEXT,
    updated_at  INTEGER NOT NULL
);
