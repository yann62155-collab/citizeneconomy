-- Grades d'entreprise : Apprenti (30 % des objets du metier), Employe (70 %), Confirme (100 %).
-- Les grades ecrits a la main des employes deviennent « Employé ».
UPDATE employees SET grade = 'Employé' WHERE role = 'EMPLOYEE';

-- Objets du metier ouverts a un grade par le patron (absent = reserve aux confirmes, au gerant et au patron).
CREATE TABLE company_grade_items (
    company_id INTEGER NOT NULL REFERENCES companies(id),
    item_id    TEXT NOT NULL,
    grade      TEXT NOT NULL CHECK (grade IN ('APPRENTI','EMPLOYE')),
    set_by     TEXT NOT NULL,
    set_at     INTEGER NOT NULL,
    PRIMARY KEY (company_id, item_id)
);

-- Prises de service des membres (heures de travail).
CREATE TABLE employee_shifts (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id  INTEGER NOT NULL REFERENCES companies(id),
    player_uuid TEXT NOT NULL REFERENCES players(uuid),
    start_at    INTEGER NOT NULL,
    end_at      INTEGER
);
CREATE INDEX ix_shifts_company ON employee_shifts(company_id, player_uuid, start_at);
CREATE INDEX ix_shifts_open ON employee_shifts(player_uuid, end_at);
