package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.CompletableFuture;

/**
 * Grades d'entreprise et heures de service.
 * <ul>
 *   <li>Apprenti : au plus 30 % des objets du metier ; Employe : au plus 70 % ; Confirme (et gerant, patron) : tout.
 *       Le patron choisit quels objets chaque grade peut fabriquer (Citizen Metiers applique la regle).
 *       Tant que l'entreprise n'a rien choisi, aucun grade n'est bride.</li>
 *   <li>Prise et fin de service : heures de la periode de paie en cours (remise a zero a chaque paie) et du mois.</li>
 * </ul>
 */
public final class GradeManager {
    public static final String APPRENTI = "Apprenti", EMPLOYE = "Employé", CONFIRME = "Confirmé";
    public static final List<String> GRADES = List.of(APPRENTI, EMPLOYE, CONFIRME);
    public static final int APPRENTI_PCT = 30, EMPLOYE_PCT = 70;
    /** un service oublie ouvert est compte au plus 12 heures */
    public static final long MAX_SHIFT = 12L * 3600_000L;

    public record Hours(long periodMillis, long monthMillis, boolean onDuty, long since) { }

    private final Database db;

    public GradeManager(Database db) { this.db = db; }

    // ------------------------------------------------------------------ grades

    /** « apprenti », « employe », « Confirmé »… vers le nom officiel, ou null. */
    public static String normalize(String raw) {
        if (raw == null) return null;
        String s = java.text.Normalizer.normalize(raw.trim(), java.text.Normalizer.Form.NFD).replaceAll("\\p{M}", "").toLowerCase(Locale.ROOT);
        return switch (s) {
            case "apprenti", "apprentie" -> APPRENTI;
            case "employe", "employee" -> EMPLOYE;
            case "confirme", "confirmee" -> CONFIRME;
            default -> null;
        };
    }

    /** 0 apprenti, 1 employe, 2 confirme / gerant / patron. */
    public static int level(String role, String grade) {
        if (!"EMPLOYEE".equals(role)) return 2;
        String g = normalize(grade);
        if (APPRENTI.equals(g)) return 0;
        if (CONFIRME.equals(g)) return 2;
        return 1;
    }

    public static String label(String role, String grade) {
        if ("OWNER".equals(role)) return "Patron";
        if ("MANAGER".equals(role)) return "Gérant";
        return switch (level(role, grade)) {
            case 0 -> APPRENTI + " (30 %)";
            case 2 -> CONFIRME + " (100 %)";
            default -> EMPLOYE + " (70 %)";
        };
    }

    /** Objets du metier ouverts aux grades : item -> « APPRENTI » ou « EMPLOYE ». */
    public CompletableFuture<Map<String, String>> items(Actor a, long companyId) {
        return db.read(c -> {
            PermissionManager.authorize(c, a, companyId, null, false);
            Map<String, String> out = new LinkedHashMap<>();
            Sql.query(c, "SELECT item_id, grade FROM company_grade_items WHERE company_id = ? ORDER BY item_id", rs -> {
                out.put(rs.getString(1), rs.getString(2));
                return 1;
            }, companyId);
            return out;
        });
    }

    /**
     * Le patron ouvre un objet a un grade (« APPRENTI », « EMPLOYE ») ou le reserve aux confirmes (« CONFIRME »).
     * jobSize = nombre d'objets du metier (Citizen Metiers) : plafonds de 30 % et 70 %.
     */
    public CompletableFuture<Void> setItem(Actor a, long companyId, String itemId, String grade, int jobSize) {
        return db.write(c -> {
            PermissionManager.authorize(c, a, companyId, Permission.MANAGE_EMPLOYEES, true);
            if (itemId == null || !itemId.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) throw new EconomyException("BAD_ITEM", "Objet invalide.");
            long now = System.currentTimeMillis();
            if ("CONFIRME".equals(grade)) {
                Sql.update(c, "DELETE FROM company_grade_items WHERE company_id = ? AND item_id = ?", companyId, itemId);
                return null;
            }
            if (!"APPRENTI".equals(grade) && !"EMPLOYE".equals(grade)) throw new EconomyException("BAD_GRADE", "Grade invalide.");
            int maxApp = jobSize * APPRENTI_PCT / 100, maxEmp = jobSize * EMPLOYE_PCT / 100;
            String cur = Sql.one(c, "SELECT grade FROM company_grade_items WHERE company_id = ? AND item_id = ?", rs -> rs.getString(1), companyId, itemId).orElse(null);
            long app = Sql.scalar(c, "SELECT COUNT(*) FROM company_grade_items WHERE company_id = ? AND grade = 'APPRENTI'", companyId);
            long all = Sql.scalar(c, "SELECT COUNT(*) FROM company_grade_items WHERE company_id = ?", companyId);
            if ("APPRENTI".equals(grade) && !"APPRENTI".equals(cur) && app + 1 > maxApp)
                throw new EconomyException("GRADE_FULL", "Les apprentis ont déjà " + maxApp + " objets sur " + jobSize + " (30 % du métier).");
            if (cur == null && all + 1 > maxEmp)
                throw new EconomyException("GRADE_FULL", "Les employés ont déjà " + maxEmp + " objets sur " + jobSize + " (70 % du métier, apprentis compris).");
            Sql.update(c, "INSERT INTO company_grade_items(company_id,item_id,grade,set_by,set_at) VALUES (?,?,?,?,?) "
                    + "ON CONFLICT(company_id,item_id) DO UPDATE SET grade = excluded.grade, set_by = excluded.set_by, set_at = excluded.set_at",
                    companyId, itemId, grade, a.id().toString(), now);
            return null;
        });
    }

    /**
     * Pour Citizen Metiers : une ligne par entreprise active du joueur
     * { matricule, niveau (0/1/2), objets apprenti (separes par des virgules), objets employe, choisi (1/0) }.
     */
    public static List<String[]> forPlayer(Connection c, UUID player) throws SQLException {
        record M(long id, String matricule, String role, String grade) { }
        List<M> ms = Sql.query(c, "SELECT co.id, COALESCE(co.matricule,''), e.role, e.grade FROM employees e JOIN companies co ON co.id = e.company_id "
                + "WHERE e.player_uuid = ? AND e.fired_at IS NULL AND co.status = 'ACTIVE'", rs -> new M(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4)), player.toString());
        List<String[]> out = new ArrayList<>();
        for (M m : ms) {
            StringJoiner app = new StringJoiner(","), emp = new StringJoiner(",");
            int[] n = {0};
            Sql.query(c, "SELECT item_id, grade FROM company_grade_items WHERE company_id = ?", rs -> {
                (rs.getString(2).equals("APPRENTI") ? app : emp).add(rs.getString(1));
                n[0]++;
                return 1;
            }, m.id());
            out.add(new String[]{m.matricule(), Integer.toString(level(m.role(), m.grade())), app.toString(), emp.toString(), n[0] > 0 ? "1" : "0"});
        }
        return out;
    }

    // ------------------------------------------------------------------ service

    private static Optional<Long> openShift(Connection c, long companyId, UUID p) throws SQLException {
        return Sql.one(c, "SELECT start_at FROM employee_shifts WHERE company_id = ? AND player_uuid = ? AND end_at IS NULL", rs -> rs.getLong(1), companyId, p.toString());
    }

    public CompletableFuture<Boolean> onDuty(UUID p, long companyId) {
        return db.read(c -> openShift(c, companyId, p).isPresent());
    }

    /** Prendre son service dans une entreprise (un seul service ouvert a la fois : l'autre est ferme). */
    public CompletableFuture<Void> start(Actor a, long companyId) {
        return db.write(c -> {
            if (Records.activeMember(c, companyId, a.id()).isEmpty()) throw new EconomyException("FORBIDDEN", "Vous ne faites pas partie de cette entreprise.");
            if (openShift(c, companyId, a.id()).isPresent()) throw new EconomyException("ALREADY", "Vous êtes déjà en service.");
            long now = System.currentTimeMillis();
            closeAll(c, a.id(), now);
            Sql.update(c, "INSERT INTO employee_shifts(company_id,player_uuid,start_at) VALUES (?,?,?)", companyId, a.id().toString(), now);
            return null;
        });
    }

    /** Fin de service. @return duree du service en millisecondes */
    public CompletableFuture<Long> end(Actor a, long companyId) {
        return db.write(c -> {
            long start = openShift(c, companyId, a.id()).orElseThrow(() -> new EconomyException("NOT_ON_DUTY", "Vous n'êtes pas en service."));
            long now = System.currentTimeMillis();
            long end = Math.min(now, start + MAX_SHIFT);
            Sql.update(c, "UPDATE employee_shifts SET end_at = ? WHERE company_id = ? AND player_uuid = ? AND end_at IS NULL", end, companyId, a.id().toString());
            return end - start;
        });
    }

    /** Deconnexion : tous les services ouverts du joueur se ferment. */
    public CompletableFuture<Integer> endAll(UUID p, long now) {
        return db.write(c -> closeAll(c, p, now));
    }

    private static int closeAll(Connection c, UUID p, long now) throws SQLException {
        return Sql.update(c, "UPDATE employee_shifts SET end_at = MIN(?, start_at + ?) WHERE player_uuid = ? AND end_at IS NULL", now, MAX_SHIFT, p.toString());
    }

    /** Heures par membre depuis la derniere paie et depuis le debut du mois (service en cours compris). */
    public CompletableFuture<Map<UUID, Hours>> hours(Actor a, long companyId, long now) {
        return db.read(c -> {
            PermissionManager.authorize(c, a, companyId, null, false);
            ZoneId z = ZoneId.of(Settings.get(c, Settings.TAX_ZONE).orElse(ZoneId.systemDefault().getId()));
            long month = LocalDate.ofInstant(Instant.ofEpochMilli(now), z).withDayOfMonth(1).atStartOfDay(z).toInstant().toEpochMilli();
            long period = Settings.get(c, EconomyScheduler.PAYROLL_LAST).map(Long::parseLong).orElse(month);
            if (period <= 0 || period > now) period = month;
            long from = Math.min(month, period);
            record S(String p, long start, Long end) { }
            List<S> shifts = Sql.query(c, "SELECT player_uuid, start_at, end_at FROM employee_shifts WHERE company_id = ? AND (end_at IS NULL OR end_at > ?)",
                    rs -> new S(rs.getString(1), rs.getLong(2), rs.getObject(3) == null ? null : rs.getLong(3)), companyId, from);
            Map<UUID, long[]> acc = new HashMap<>();
            for (S s : shifts) {
                long end = s.end() == null ? Math.min(now, s.start() + MAX_SHIFT) : s.end();
                long[] v = acc.computeIfAbsent(UUID.fromString(s.p()), k -> new long[4]);
                v[0] += Math.max(0, end - Math.max(s.start(), period));
                v[1] += Math.max(0, end - Math.max(s.start(), month));
                if (s.end() == null) { v[2] = 1; v[3] = s.start(); }
            }
            Map<UUID, Hours> out = new HashMap<>();
            acc.forEach((k, v) -> out.put(k, new Hours(v[0], v[1], v[2] == 1, v[3])));
            return out;
        });
    }
}
