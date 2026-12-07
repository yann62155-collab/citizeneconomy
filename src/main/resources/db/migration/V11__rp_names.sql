-- V11 : nom RP des joueurs. Le pseudo Minecraft reste dans players.name (technique) ; tout ce qui est affiche
-- aux joueurs passe par cette vue : "Prenom Nom" du recensement, sinon "Citoyen sans fiche".
-- admin_name = nom RP + pseudo, reserve aux ecrans d'administration.
CREATE VIEW v_players AS
SELECT p.uuid AS uuid,
       COALESCE((SELECT TRIM(c.first_name) || ' ' || TRIM(c.last_name) FROM census c
                 WHERE c.player_uuid = p.uuid AND TRIM(c.first_name) <> '' AND TRIM(c.last_name) <> ''), 'Citoyen sans fiche') AS name,
       p.name AS mc_name,
       COALESCE((SELECT TRIM(c.first_name) || ' ' || TRIM(c.last_name) FROM census c
                 WHERE c.player_uuid = p.uuid AND TRIM(c.first_name) <> '' AND TRIM(c.last_name) <> ''), 'Citoyen sans fiche') || ' (' || p.name || ')' AS admin_name,
       p.first_seen AS first_seen,
       p.last_seen AS last_seen
FROM players p
