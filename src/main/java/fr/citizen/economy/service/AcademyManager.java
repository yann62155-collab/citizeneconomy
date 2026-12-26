package fr.citizen.economy.service;

import fr.citizen.economy.domain.Actor;
import fr.citizen.economy.domain.Company;
import fr.citizen.economy.domain.CompanyStatus;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Académie : entreprises à l'emblème ACA. Les employés de l'Académie (les professeurs) gèrent les élèves,
 * les maisons (3 au plus), les points de maison et distribuent des parchemins de compétence.
 * Un employé de l'Académie ne peut pas être élève de cette Académie.
 */
public final class AcademyManager {
    public static final String EMBLEM = "ACA";
    public static final int MAX_HOUSES = 3;
    public static final int MAX_POINTS = 1000;
    public static final int MAX_PARCHEMINS = 640;

    public record House(long id, long companyId, String name, String color, long points) { }

    public record Student(long id, long companyId, UUID player, Long houseId, long points, long parchemins, long addedAt) { }

    public record LogLine(long at, String kind, long amount, String reason, UUID student, UUID actor, Long houseId) { }

    /** Points attribués à une maison : de quoi annoncer à tout le serveur. */
    public record Award(String academy, String house, String color, long amount, String reason, List<UUID> students) { }

    private static final Sql.RowMapper<House> HOUSE = rs -> new House(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getLong(5));
    private static final String HOUSE_SELECT = "SELECT id, company_id, name, color, points FROM academy_houses ";
    private static final Sql.RowMapper<Student> STUDENT = rs -> {
        long h = rs.getLong(4);
        Long house = rs.wasNull() ? null : h;
        return new Student(rs.getLong(1), rs.getLong(2), UUID.fromString(rs.getString(3)), house, rs.getLong(5), rs.getLong(6), rs.getLong(7));
    };
    private static final String STUDENT_SELECT = "SELECT id, company_id, player_uuid, house_id, points, parchemins, added_at FROM academy_students ";

    private final Database db;

    public AcademyManager(Database db) { this.db = db; }

    public static boolean isAcademy(Company c) {
        return c != null && EMBLEM.equalsIgnoreCase(c.emblem() == null ? "" : c.emblem().trim()) && c.status() == CompanyStatus.ACTIVE;
    }

    // ------------------------------------------------------------------ droits

    /** Académies que l'acteur peut gérer : celles dont il est employé (toutes pour l'administration). */
    public CompletableFuture<List<Company>> academiesOf(Actor a) {
        return db.read(c -> academies(c, a));
    }

    public CompletableFuture<Boolean> isProfessor(Actor a) {
        return db.read(c -> !academies(c, a).isEmpty());
    }

    private static List<Company> academies(Connection c, Actor a) throws SQLException {
        List<Long> ids = Sql.query(c, "SELECT id FROM companies WHERE upper(trim(emblem))=? AND status='ACTIVE' ORDER BY name", rs -> rs.getLong(1), EMBLEM);
        List<Company> out = new ArrayList<>();
        for (long id : ids) {
            if (a.admin() || Records.activeMember(c, id, a.id()).isPresent()) out.add(Records.company(c, id));
        }
        return out;
    }

    private static Company professor(Connection c, Actor a, long companyId) throws SQLException {
        Company co = Records.company(c, companyId);
        if (!isAcademy(co)) throw new EconomyException("NOT_ACADEMY", "Cette entreprise n'est pas une Académie active (emblème ACA).");
        if (!a.admin() && Records.activeMember(c, companyId, a.id()).isEmpty())
            throw new EconomyException("FORBIDDEN", "Réservé aux employés de l'Académie.");
        return co;
    }

    // ------------------------------------------------------------------ lecture

    public CompletableFuture<List<House>> houses(Actor a, long companyId) {
        return db.read(c -> { professor(c, a, companyId); return houses(c, companyId); });
    }

    private static List<House> houses(Connection c, long companyId) throws SQLException {
        return Sql.query(c, HOUSE_SELECT + "WHERE company_id=? AND deleted_at IS NULL ORDER BY points DESC, name", HOUSE, companyId);
    }

    public CompletableFuture<List<Student>> students(Actor a, long companyId) {
        return db.read(c -> {
            professor(c, a, companyId);
            return Sql.query(c, STUDENT_SELECT + "WHERE company_id=? AND removed_at IS NULL ORDER BY points DESC, added_at", STUDENT, companyId);
        });
    }

    public CompletableFuture<List<LogLine>> log(Actor a, long companyId, int limit) {
        return db.read(c -> {
            professor(c, a, companyId);
            return Sql.query(c, "SELECT at, kind, amount, reason, student_uuid, actor_uuid, house_id FROM academy_log WHERE company_id=? ORDER BY at DESC, id DESC LIMIT ?",
                    rs -> {
                        String s = rs.getString(5);
                        long h = rs.getLong(7);
                        Long house = rs.wasNull() ? null : h;
                        return new LogLine(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getString(4),
                                s == null ? null : UUID.fromString(s), UUID.fromString(rs.getString(6)), house);
                    }, companyId, Math.max(1, Math.min(limit, 200)));
        });
    }

    // ------------------------------------------------------------------ maisons

    public CompletableFuture<Long> createHouse(Actor a, long companyId, String name, String color) {
        return db.write(c -> {
            professor(c, a, companyId);
            String n = Validation.text(name, 2, 24, "Nom de la maison");
            String col = color(color);
            List<House> hs = houses(c, companyId);
            if (hs.size() >= MAX_HOUSES) throw new EconomyException("MAX_HOUSES", "L'Académie a déjà " + MAX_HOUSES + " maisons (maximum).");
            for (House h : hs) if (h.name().equalsIgnoreCase(n)) throw new EconomyException("HOUSE_EXISTS", "Cette maison existe déjà.");
            long now = System.currentTimeMillis();
            long id = Sql.insert(c, "INSERT INTO academy_houses(company_id,name,color,points,created_by,created_at) VALUES (?,?,?,0,?,?)",
                    companyId, n, col, a.id().toString(), now);
            log(c, companyId, id, null, a, "HOUSE_CREATED", 0, n, now);
            return id;
        });
    }

    public CompletableFuture<Void> deleteHouse(Actor a, long companyId, long houseId) {
        return db.write(c -> {
            professor(c, a, companyId);
            House h = house(c, companyId, houseId);
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE academy_houses SET deleted_at=? WHERE id=?", now, h.id());
            Sql.update(c, "UPDATE academy_students SET house_id=NULL WHERE house_id=?", h.id());
            log(c, companyId, h.id(), null, a, "HOUSE_DELETED", 0, h.name(), now);
            return null;
        });
    }

    private static House house(Connection c, long companyId, long houseId) throws SQLException {
        return Sql.one(c, HOUSE_SELECT + "WHERE id=? AND company_id=? AND deleted_at IS NULL", HOUSE, houseId, companyId)
                .orElseThrow(() -> new EconomyException("HOUSE_UNKNOWN", "Maison introuvable."));
    }

    /** Maison par son nom (sans tenir compte de la casse), pour les champs de saisie. */
    public CompletableFuture<House> houseByName(Actor a, long companyId, String name) {
        return db.read(c -> {
            professor(c, a, companyId);
            String n = name == null ? "" : name.trim();
            for (House h : houses(c, companyId)) if (h.name().equalsIgnoreCase(n)) return h;
            throw new EconomyException("HOUSE_UNKNOWN", "Maison introuvable : écrivez son nom exact.");
        });
    }

    private static String color(String raw) {
        String s = raw == null ? "" : raw.trim();
        if (s.isEmpty()) return "#C9A24A";
        if (!s.startsWith("#")) s = "#" + s;
        if (!s.matches("#[0-9a-fA-F]{6}")) throw new EconomyException("BAD_COLOR", "Couleur invalide : format #RRGGBB (ex : #9B2323).");
        return s.toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ élèves

    public CompletableFuture<Void> addStudent(Actor a, long companyId, UUID player, String name) {
        return db.write(c -> {
            Company co = professor(c, a, companyId);
            if (Records.activeMember(c, companyId, player).isPresent())
                throw new EconomyException("STAFF_NOT_STUDENT", "Les employés de l'Académie ne peuvent pas être élèves.");
            if (activeStudent(c, companyId, player).isPresent()) throw new EconomyException("ALREADY_STUDENT", "Ce joueur est déjà élève de l'Académie.");
            long now = System.currentTimeMillis();
            Records.touchPlayer(c, player, name, now);
            Sql.insert(c, "INSERT INTO academy_students(company_id,player_uuid,points,parchemins,added_by,added_at) VALUES (?,?,0,0,?,?)",
                    companyId, player, a.id().toString(), now);
            log(c, companyId, null, player, a, "STUDENT_ADDED", 0, "", now);
            // robe grise a l'entree ; un ancien eleve garde la robe qu'il a deja
            Sql.update(c, "INSERT INTO academy_robes(player_uuid,wanted,given,updated_at) VALUES (?,?,NULL,?) ON CONFLICT(player_uuid) DO NOTHING",
                    player, ROBE_GRISE, now);
            Records.notify(c, player, "ACADEMY", "Vous êtes maintenant élève de « " + co.name() + " ».", now);
            return null;
        });
    }

    public CompletableFuture<Void> removeStudent(Actor a, long companyId, UUID player) {
        return db.write(c -> {
            professor(c, a, companyId);
            Student s = student(c, companyId, player);
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE academy_students SET removed_at=? WHERE id=?", now, s.id());
            log(c, companyId, s.houseId(), player, a, "STUDENT_REMOVED", 0, "", now);
            return null;
        });
    }

    public CompletableFuture<String> setHouse(Actor a, long companyId, UUID player, Long houseId) {
        return db.write(c -> {
            professor(c, a, companyId);
            Student s = student(c, companyId, player);
            String label = "aucune";
            long now = System.currentTimeMillis();
            if (houseId != null) {
                House h = house(c, companyId, houseId);
                label = h.name();
                // la robe grise (ou celle d'une autre maison) est remplacee par celle de la nouvelle maison
                Sql.update(c, "INSERT INTO academy_robes(player_uuid,wanted,given,updated_at) VALUES (?,?,NULL,?) "
                        + "ON CONFLICT(player_uuid) DO UPDATE SET wanted=excluded.wanted, updated_at=excluded.updated_at",
                        player, robeFor(h.name(), h.color()), now);
            }
            Sql.update(c, "UPDATE academy_students SET house_id=? WHERE id=?", houseId, s.id());
            log(c, companyId, houseId, player, a, "STUDENT_HOUSE", 0, label, now);
            if (houseId != null) Records.notify(c, player, "ACADEMY", "Vous rejoignez la maison « " + label + " ».", now);
            return label;
        });
    }

    // ------------------------------------------------------------------ robes

    public static final String ROBE_GRISE = "grise", ROBE_RENARD = "renard", ROBE_HIBOU = "hibou", ROBE_CERF = "cerf";
    public static final List<String> ROBES = List.of(ROBE_GRISE, ROBE_RENARD, ROBE_HIBOU, ROBE_CERF);

    /**
     * Robe d'une maison : d'apres son nom (Renard Ardent, Hibou Lunaire, Cerf d'Ambre),
     * sinon d'apres sa couleur (rouge, bleu, orange), sinon grise.
     */
    public static String robeFor(String houseName, String color) {
        String n = houseName == null ? "" : houseName.toLowerCase(Locale.ROOT);
        if (n.contains("renard")) return ROBE_RENARD;
        if (n.contains("hibou")) return ROBE_HIBOU;
        if (n.contains("cerf")) return ROBE_CERF;
        try {
            String hex = color == null ? "" : color.trim().replace("#", "");
            int rgb = Integer.parseInt(hex, 16);
            float[] hsb = java.awt.Color.RGBtoHSB((rgb >> 16) & 255, (rgb >> 8) & 255, rgb & 255, null);
            if (hsb[1] < 0.25f) return ROBE_GRISE;
            float deg = hsb[0] * 360f;
            if (deg < 18 || deg >= 330) return ROBE_RENARD;
            if (deg < 50) return ROBE_CERF;
            if (deg >= 180 && deg < 265) return ROBE_HIBOU;
        } catch (RuntimeException ignored) { }
        return ROBE_GRISE;
    }

    /** Robes a remettre aux joueurs connectes : joueur -> robe voulue (differente de la derniere remise). */
    public CompletableFuture<Map<UUID, String>> pendingRobes(Collection<UUID> online) {
        return db.read(c -> {
            Map<UUID, String> out = new LinkedHashMap<>();
            for (UUID id : online) {
                Sql.one(c, "SELECT wanted FROM academy_robes WHERE player_uuid=? AND (given IS NULL OR given <> wanted)",
                        rs -> rs.getString(1), id).ifPresent(w -> out.put(id, w));
            }
            return out;
        });
    }

    /** La robe a ete remise (les autres robes de l'Academie ont ete retirees de l'inventaire). */
    public CompletableFuture<Void> robeGiven(UUID player, String robe) {
        return db.write(c -> {
            Sql.update(c, "UPDATE academy_robes SET given=?, updated_at=? WHERE player_uuid=?", robe, System.currentTimeMillis(), player);
            return null;
        });
    }

    private static Optional<Student> activeStudent(Connection c, long companyId, UUID player) throws SQLException {
        return Sql.one(c, STUDENT_SELECT + "WHERE company_id=? AND player_uuid=? AND removed_at IS NULL", STUDENT, companyId, player);
    }

    private static Student student(Connection c, long companyId, UUID player) throws SQLException {
        return activeStudent(c, companyId, player).orElseThrow(() -> new EconomyException("NOT_STUDENT", "Ce joueur n'est pas élève de l'Académie."));
    }

    // ------------------------------------------------------------------ points de maison

    /**
     * Donne (ou retire) des points aux maisons des élèves cités : chaque maison concernée reçoit le montant une fois,
     * chaque élève cité voit ses points personnels augmenter du même montant.
     */
    public CompletableFuture<List<Award>> award(Actor a, long companyId, List<UUID> players, long amount, String reason) {
        return db.write(c -> {
            Company co = professor(c, a, companyId);
            if (amount == 0 || Math.abs(amount) > MAX_POINTS)
                throw new EconomyException("BAD_POINTS", "Nombre de points entre 1 et " + MAX_POINTS + " (négatif pour retirer).");
            String why = Validation.text(reason, 3, 120, "Raison");
            if (players.isEmpty()) throw new EconomyException("NO_STUDENT", "Citez au moins un élève.");
            Map<Long, List<UUID>> byHouse = new LinkedHashMap<>();
            for (UUID p : new LinkedHashSet<>(players)) {
                Student s = student(c, companyId, p);
                if (s.houseId() == null) throw new EconomyException("NO_HOUSE", "Un des élèves n'a pas encore de maison.");
                byHouse.computeIfAbsent(s.houseId(), k -> new ArrayList<>()).add(p);
            }
            long now = System.currentTimeMillis();
            List<Award> out = new ArrayList<>();
            for (Map.Entry<Long, List<UUID>> e : byHouse.entrySet()) {
                House h = house(c, companyId, e.getKey());
                Sql.update(c, "UPDATE academy_houses SET points=points+? WHERE id=?", amount, h.id());
                for (UUID p : e.getValue()) {
                    Sql.update(c, "UPDATE academy_students SET points=points+? WHERE company_id=? AND player_uuid=? AND removed_at IS NULL", amount, companyId, p);
                    log(c, companyId, h.id(), p, a, "POINTS", amount, why, now);
                }
                out.add(new Award(co.name(), h.name(), h.color(), amount, why, List.copyOf(e.getValue())));
            }
            Records.audit(c, a.id(), "ACADEMY_POINTS", "company", companyId, amount + " " + why, now);
            return out;
        });
    }

    // ------------------------------------------------------------------ parchemins

    /** Vérifie que l'acteur est professeur de cette Académie et que le joueur en est élève. */
    public CompletableFuture<Void> requireStudent(Actor a, long companyId, UUID player) {
        return db.read(c -> { professor(c, a, companyId); student(c, companyId, player); return null; });
    }

    /** Enregistre les parchemins remis à un élève (le don de l'objet est fait par la plateforme). */
    public CompletableFuture<Void> recordParchemins(Actor a, long companyId, UUID player, int count) {
        return db.write(c -> {
            professor(c, a, companyId);
            if (count < 1 || count > MAX_PARCHEMINS) throw new EconomyException("BAD_QTY", "Entre 1 et " + MAX_PARCHEMINS + " parchemins.");
            Student s = student(c, companyId, player);
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE academy_students SET parchemins=parchemins+? WHERE id=?", count, s.id());
            log(c, companyId, s.houseId(), player, a, "PARCHEMINS", count, "", now);
            return null;
        });
    }

    /** Académie (dont l'acteur est professeur) où ce joueur est élève : pour /professeur <élève>. */
    public CompletableFuture<Company> academyOfStudent(Actor a, UUID player) {
        return db.read(c -> {
            List<Company> mine = academies(c, a);
            if (mine.isEmpty()) throw new EconomyException("FORBIDDEN", "Réservé aux employés de l'Académie.");
            for (Company co : mine) if (activeStudent(c, co.id(), player).isPresent()) return co;
            throw new EconomyException("NOT_STUDENT", "Ce joueur n'est pas élève de votre Académie (ajoutez-le avec /professeur).");
        });
    }

    private static void log(Connection c, long companyId, Long houseId, UUID student, Actor a, String kind, long amount, String reason, long now) throws SQLException {
        Sql.update(c, "INSERT INTO academy_log(company_id,house_id,student_uuid,actor_uuid,kind,amount,reason,at) VALUES (?,?,?,?,?,?,?,?)",
                companyId, houseId, student, a.id().toString(), kind, amount, reason == null ? "" : reason, now);
    }
}
