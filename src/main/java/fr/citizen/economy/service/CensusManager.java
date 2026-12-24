package fr.citizen.economy.service;

import fr.citizen.economy.domain.Actor;
import fr.citizen.economy.persistence.Database;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * Recensement des citoyens du royaume : prenom, nom, age, profession.
 * Le joueur demande lui-meme son recensement (prenom, nom, age) ; le Conseil du royaume (employes de la couronne,
 * Conseil royal, admins) valide ou refuse la demande. Le Conseil peut aussi remplir ou corriger une fiche.
 * La profession est le secteur de son entreprise (proprietaire, sinon gerant, sinon employe), sauf si un admin en fixe une.
 */
public final class CensusManager {
    public static final int MAX_NAME = 20;
    public static final int MAX_PROFESSION = 32;
    public static final int MAX_AGE = 999;
    public static final String NO_JOB = "Sans emploi";
    private static final Pattern NAME = Pattern.compile("^[\\p{L}][\\p{L} '\\-]*$");
    private static final Pattern PROFESSION = Pattern.compile("^[\\p{L}\\p{N} '&.\\-]+$");

    /** Fiche brute (profession = profession fixee par un admin, vide si automatique). */
    public record Entry(UUID player, String playerName, String firstName, String lastName, int age, String profession,
                        boolean validated, long updatedAt) {
        public boolean complete() { return !firstName.isEmpty() && !lastName.isEmpty() && age > 0; }
    }

    /** Ce qui s'affiche (liste Tab, ecrans) : profession deja resolue. */
    public record Card(String firstName, String lastName, int age, String profession, boolean validated) { }

    /** Ligne de la liste d'administration : tous les joueurs connus, recenses ou non. */
    public record Row(UUID player, String playerName, Entry entry) { }

    private final Database db;

    public CensusManager(Database db) { this.db = db; }

    private static final String SELECT = "SELECT c.player_uuid, p.name, c.first_name, c.last_name, c.age, c.profession, c.validated, c.updated_at "
            + "FROM census c JOIN players p ON p.uuid = c.player_uuid ";

    private static final Sql.RowMapper<Entry> ENTRY = rs -> new Entry(UUID.fromString(rs.getString(1)), rs.getString(2),
            rs.getString(3), rs.getString(4), rs.getInt(5), rs.getString(6), rs.getInt(7) == 1, rs.getLong(8));

    // ------------------------------------------------------------------ lecture

    public CompletableFuture<Optional<Entry>> get(UUID player) {
        return db.read(c -> Sql.one(c, SELECT + "WHERE c.player_uuid = ?", ENTRY, player));
    }

    /**
     * Profession automatique : grade et metier de l'entreprise ACTIVE du joueur (patron, sinon gerant, sinon employe),
     * ex. « Apprenti forgeron », « Forgeron confirmé », « Maître tavernier ». Sans metier connu : le secteur. Sinon "Sans emploi".
     */
    public CompletableFuture<String> autoProfession(UUID player) {
        return db.read(c -> Sql.one(c, "SELECT co.sector, COALESCE(co.emblem,''), e.role, COALESCE(e.grade,'') FROM employees e JOIN companies co ON co.id = e.company_id "
                        + "WHERE e.player_uuid = ? AND e.fired_at IS NULL AND co.status = 'ACTIVE' "
                        + "ORDER BY CASE e.role WHEN 'OWNER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END, e.hired_at LIMIT 1",
                rs -> title(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)), player).orElse(NO_JOB));
    }

    /** Nom du metier (personne) pour un embleme, ou null. */
    static String trade(String emblem) {
        String k = emblem == null ? "" : emblem.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (k) {
            case "FOR", "FORGERON" -> "forgeron";
            case "MEN", "MENUISIER" -> "menuisier";
            case "RES", "RESTAURANT" -> "restaurateur";
            case "TAV", "TAVERNE" -> "tavernier";
            case "POT", "POTIONNISTE" -> "potionniste";
            case "POI", "POISSONNIER" -> "poissonnier";
            case "CON", "CONCESSIONNAIRE" -> "concessionnaire";
            case "LIB", "LIBRAIRIE" -> "libraire";
            case "HOP", "HOPITAL" -> "médecin";
            case "JOU", "JOURNAL" -> "journaliste";
            case "ACA", "ACADEMIE" -> "professeur";
            case "BAN", "BANQUE" -> "banquier";
            case "IMM", "AGENT_IMMOBILIER" -> "agent immobilier";
            default -> null;
        };
    }

    /** « Apprenti forgeron », « Forgeron », « Forgeron confirmé », « Gérant forgeron », « Maître forgeron ». */
    static String title(String sector, String emblem, String role, String grade) {
        String t = trade(emblem);
        if (t == null) return sector == null || sector.isBlank() ? NO_JOB : sector;
        String cap = Character.toUpperCase(t.charAt(0)) + t.substring(1);
        if ("OWNER".equals(role)) return "Maître " + t;
        if ("MANAGER".equals(role)) return "Gérant " + t;
        return switch (GradeManager.level(role, grade)) {
            case 0 -> "Apprenti " + t;
            case 2 -> cap + " confirmé";
            default -> cap;
        };
    }

    /** Toutes les fiches resolues, pour la liste Tab (une seule lecture). */
    public CompletableFuture<Map<UUID, Card>> cards() {
        return db.read(c -> {
            Map<UUID, String> jobs = new HashMap<>();
            Sql.query(c, "SELECT e.player_uuid, co.sector, COALESCE(co.emblem,''), e.role, COALESCE(e.grade,'') FROM employees e JOIN companies co ON co.id = e.company_id "
                    + "WHERE e.fired_at IS NULL AND co.status = 'ACTIVE' "
                    + "ORDER BY e.player_uuid, CASE e.role WHEN 'OWNER' THEN 0 WHEN 'MANAGER' THEN 1 ELSE 2 END, e.hired_at", rs -> {
                jobs.putIfAbsent(UUID.fromString(rs.getString(1)), title(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)));
                return 1;
            });
            Map<UUID, Card> out = new HashMap<>();
            for (Entry e : Sql.query(c, SELECT, ENTRY)) out.put(e.player(), card(e, jobs.get(e.player())));
            return out;
        });
    }

    static Card card(Entry e, String job) {
        String prof = !e.profession().isEmpty() ? e.profession() : (job == null || job.isBlank() ? NO_JOB : job);
        return new Card(e.firstName(), e.lastName(), e.age(), clip(prof, MAX_PROFESSION), e.validated());
    }

    public CompletableFuture<List<Row>> list(Actor admin, int limit) {
        return db.read(c -> {
            requireCensus(c, admin);
            return Sql.query(c, "SELECT p.uuid, p.name, c.player_uuid, p.name, c.first_name, c.last_name, c.age, c.profession, c.validated, c.updated_at "
                            + "FROM players p LEFT JOIN census c ON c.player_uuid = p.uuid "
                            + "ORDER BY c.validated IS NULL, c.validated, c.last_name, c.first_name, p.name LIMIT ?",
                    rs -> {
                        UUID id = UUID.fromString(rs.getString(1));
                        Entry e = rs.getString(3) == null ? null : new Entry(id, rs.getString(4), rs.getString(5), rs.getString(6),
                                rs.getInt(7), rs.getString(8), rs.getInt(9) == 1, rs.getLong(10));
                        return new Row(id, rs.getString(2), e);
                    }, Math.max(1, Math.min(limit, 150)));
        });
    }

    // ------------------------------------------------------------------ droits

    /** Seuls les employes de la couronne, les admins et le Conseil royal valident les recensements. */
    static void requireCensus(java.sql.Connection c, Actor actor) throws java.sql.SQLException {
        if (actor.admin() || actor.isCouncil() || RoyalStaffManager.isStaff(c, actor.id())) return;
        throw new EconomyException("FORBIDDEN", "La validation des recensements est réservée au Conseil du royaume.");
    }

    public CompletableFuture<Boolean> canCensus(Actor actor) {
        return db.read(c -> actor.admin() || actor.isCouncil() || RoyalStaffManager.isStaff(c, actor.id()));
    }

    // ------------------------------------------------------------------ demande du joueur

    /**
     * Le joueur envoie (ou corrige) sa demande de recensement : fiche enregistree non validee,
     * et chaque employe de la couronne recoit une notification pour la valider.
     */
    public CompletableFuture<Void> request(Actor player, String firstName, String lastName, String age) {
        return db.write(c -> {
            String fn = name(firstName, "Prénom"), ln = name(lastName, "Nom");
            int ag = age(age);
            Optional<Entry> cur = Sql.one(c, SELECT + "WHERE c.player_uuid = ?", ENTRY, player.id());
            if (cur.isPresent() && cur.get().validated())
                throw new EconomyException("ALREADY", "Votre recensement est déjà validé. Pour une correction, adressez-vous au Conseil du royaume.");
            if (!Sql.exists(c, "SELECT 1 FROM players WHERE uuid = ?", player.id()))
                throw new EconomyException("NOT_FOUND", "Joueur inconnu.");
            long now = System.currentTimeMillis();
            Sql.update(c, "INSERT INTO census(player_uuid,first_name,last_name,age,profession,updated_at) VALUES (?,?,?,?,'',?) "
                    + "ON CONFLICT(player_uuid) DO UPDATE SET first_name = excluded.first_name, last_name = excluded.last_name, "
                    + "age = excluded.age, updated_at = excluded.updated_at", player.id(), fn, ln, ag, now);
            Records.audit(c, player.id(), "CENSUS_REQUEST", "PLAYER", player.id(), fn + " " + ln + ", " + ag + " ans", now);
            String msg = "Demande de recensement : " + fn + " " + ln + " (" + ag + " ans) attend la validation du Conseil (/recensement).";
            for (UUID s : Sql.query(c, "SELECT player_uuid FROM royal_staff", rs -> UUID.fromString(rs.getString(1))))
                if (!s.equals(player.id())) Records.notify(c, s, "CENSUS", msg, now);
            return null;
        });
    }

    /** Le Conseil refuse une demande non validee : la fiche est effacee et le joueur peut en envoyer une nouvelle. */
    public CompletableFuture<Void> adminReject(Actor admin, UUID player, String reason) {
        return db.write(c -> {
            requireCensus(c, admin);
            Entry e = Sql.one(c, SELECT + "WHERE c.player_uuid = ?", ENTRY, player)
                    .orElseThrow(() -> new EconomyException("NOT_FOUND", "Aucune demande de recensement pour ce joueur."));
            if (e.validated()) throw new EconomyException("ALREADY", "Ce recensement est déjà validé : rouvrez-le ou effacez-le.");
            String why = reason == null ? "" : reason.trim().replaceAll("\\s+", " ");
            if (why.length() > 120) why = why.substring(0, 120).trim();
            long now = System.currentTimeMillis();
            Sql.update(c, "DELETE FROM census WHERE player_uuid = ?", player);
            Records.audit(c, admin.id(), "CENSUS_REJECT", "PLAYER", player, why, now);
            Records.notify(c, player, "CENSUS", "Votre demande de recensement a été refusée par le Conseil du royaume"
                    + (why.isEmpty() ? "." : " : " + why + ".") + " Corrigez-la et renvoyez-la avec /recensement.", now);
            return null;
        });
    }

    // ------------------------------------------------------------------ administration

    /** Un agent de la couronne ou un admin remplit/corrige une fiche (meme validee). Profession vide = profession automatique de l'entreprise. */
    public CompletableFuture<Void> adminSet(Actor admin, UUID player, String firstName, String lastName, String age, String profession) {
        return db.write(c -> {
            requireCensus(c, admin);
            String fn = name(firstName, "Prénom"), ln = name(lastName, "Nom");
            int ag = age(age);
            String prof = profession(profession);
            if (!Sql.exists(c, "SELECT 1 FROM players WHERE uuid = ?", player))
                throw new EconomyException("NOT_FOUND", "Joueur inconnu.");
            long now = System.currentTimeMillis();
            Sql.update(c, "INSERT INTO census(player_uuid,first_name,last_name,age,profession,updated_at) VALUES (?,?,?,?,?,?) "
                    + "ON CONFLICT(player_uuid) DO UPDATE SET first_name = excluded.first_name, last_name = excluded.last_name, "
                    + "age = excluded.age, profession = excluded.profession, updated_at = excluded.updated_at", player, fn, ln, ag, prof, now);
            Records.audit(c, admin.id(), "CENSUS_EDIT", "PLAYER", player, fn + " " + ln + ", " + ag + " ans" + (prof.isEmpty() ? "" : ", " + prof), now);
            Records.notify(c, player, "CENSUS", "L'administration a mis à jour votre recensement : " + fn + " " + ln + ", " + ag + " ans.", now);
            return null;
        });
    }

    public CompletableFuture<Void> adminUnlock(Actor admin, UUID player) {
        return db.write(c -> {
            requireCensus(c, admin);
            long now = System.currentTimeMillis();
            if (Sql.update(c, "UPDATE census SET validated = 0, validated_at = NULL, updated_at = ? WHERE player_uuid = ?", now, player) == 0)
                throw new EconomyException("NOT_FOUND", "Ce joueur n'est pas recensé.");
            Records.audit(c, admin.id(), "CENSUS_UNLOCK", "PLAYER", player, "", now);
            Records.notify(c, player, "CENSUS", "Votre recensement a été rouvert : corrigez-le puis validez-le à nouveau (/recensement).", now);
            return null;
        });
    }

    public CompletableFuture<Void> adminValidate(Actor admin, UUID player) {
        return db.write(c -> {
            requireCensus(c, admin);
            Entry e = Sql.one(c, SELECT + "WHERE c.player_uuid = ?", ENTRY, player)
                    .orElseThrow(() -> new EconomyException("NOT_FOUND", "Ce joueur n'est pas recensé."));
            if (!e.complete()) throw new EconomyException("INCOMPLETE", "Fiche incomplète : prénom, nom et âge sont obligatoires.");
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE census SET validated = 1, validated_at = ?, updated_at = ? WHERE player_uuid = ?", now, now, player);
            Records.audit(c, admin.id(), "CENSUS_VALIDATE", "PLAYER", player, "par l'administration", now);
            Records.notify(c, player, "CENSUS", "Votre recensement a été validé par le Conseil du royaume : bienvenue, " + e.firstName() + " " + e.lastName() + " !", now);
            return null;
        });
    }

    public CompletableFuture<Void> adminDelete(Actor admin, UUID player) {
        return db.write(c -> {
            requireCensus(c, admin);
            long now = System.currentTimeMillis();
            if (Sql.update(c, "DELETE FROM census WHERE player_uuid = ?", player) == 0)
                throw new EconomyException("NOT_FOUND", "Ce joueur n'est pas recensé.");
            Records.audit(c, admin.id(), "CENSUS_DELETE", "PLAYER", player, "", now);
            Records.notify(c, player, "CENSUS", "Votre recensement a été effacé par l'administration : refaites-le avec /recensement.", now);
            return null;
        });
    }

    // ------------------------------------------------------------------ validation des saisies

    static String name(String s, String field) {
        String v = s == null ? "" : s.trim().replaceAll("\\s+", " ");
        if (v.isEmpty()) throw new EconomyException("BAD_TEXT", field + " obligatoire.");
        if (v.length() > MAX_NAME) throw new EconomyException("BAD_TEXT", field + " : " + MAX_NAME + " caractères maximum.");
        if (!NAME.matcher(v).matches()) throw new EconomyException("BAD_TEXT", field + " : lettres, espaces, ' et - uniquement.");
        return v;
    }

    static int age(String s) {
        int v;
        try { v = Integer.parseInt(s == null ? "" : s.trim()); }
        catch (NumberFormatException e) { throw new EconomyException("BAD_AGE", "Âge invalide : indiquez un nombre."); }
        if (v < 1 || v > MAX_AGE) throw new EconomyException("BAD_AGE", "Âge invalide (1 à " + MAX_AGE + ").");
        return v;
    }

    static String profession(String s) {
        String v = s == null ? "" : s.trim().replaceAll("\\s+", " ");
        if (v.isEmpty()) return "";
        if (v.length() > MAX_PROFESSION) throw new EconomyException("BAD_TEXT", "Profession : " + MAX_PROFESSION + " caractères maximum.");
        if (!PROFESSION.matcher(v).matches()) throw new EconomyException("BAD_TEXT", "Profession : caractères interdits.");
        return v;
    }

    private static String clip(String s, int max) { return s.length() <= max ? s : s.substring(0, max).trim(); }
}
