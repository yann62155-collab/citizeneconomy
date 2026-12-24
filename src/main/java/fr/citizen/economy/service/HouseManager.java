package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.*;
import java.time.temporal.TemporalAdjusters;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Maisons a louer. Un admin pose la zone et la porte ; la maison apparait chez les agents immobiliers (embleme IMM).
 * L'agent fait une offre (loyer par semaine), le joueur l'accepte et paie la premiere semaine.
 * Ensuite le loyer est preleve chaque samedi a 22 h (heure du royaume), meme hors ligne.
 * Loyer impaye : le joueur perd ses droits, la maison redevient libre.
 */
public final class HouseManager {
    public static final String EMBLEM = "IMM";
    public static final long OFFER_TTL = 3L * 24 * 3600_000L;
    public static final long MAX_RENT = 1_000_000L;
    static final String LAST = "houses.last_boundary";

    public record House(long id, String name, String dim, int x1, int y1, int z1, int x2, int y2, int z2, int doorX, int doorY, int doorZ,
                        String status, long agencyId, UUID tenant, String tenantName, long rent, long offerAt, long since, long paidUntil) {
        public boolean contains(String d, int x, int y, int z) {
            return dim.equals(d) && x >= x1 && x <= x2 && y >= y1 && y <= y2 && z >= z1 && z <= z2;
        }
        public boolean isDoor(String d, int x, int y, int z) {
            return dim.equals(d) && x == doorX && z == doorZ && Math.abs(y - doorY) <= 1;
        }
    }

    private final Database db;

    public HouseManager(Database db) { this.db = db; }

    // ------------------------------------------------------------------ outils

    private static ZoneId zone(Connection c) throws SQLException {
        return ZoneId.of(Settings.get(c, Settings.TAX_ZONE).orElse(ZoneId.systemDefault().getId()));
    }

    /** Dernier samedi 22 h passe (ou maintenant si c'est pile l'heure). */
    static long lastBoundary(long now, ZoneId z) {
        ZonedDateTime t = Instant.ofEpochMilli(now).atZone(z);
        ZonedDateTime b = t.with(TemporalAdjusters.previousOrSame(DayOfWeek.SATURDAY)).withHour(22).withMinute(0).withSecond(0).withNano(0);
        if (b.isAfter(t)) b = b.minusWeeks(1);
        return b.toInstant().toEpochMilli();
    }

    static long nextBoundary(long now, ZoneId z) {
        return Instant.ofEpochMilli(lastBoundary(now, z)).atZone(z).plusWeeks(1).toInstant().toEpochMilli();
    }

    private static final String SELECT = "SELECT h.id, h.name, h.dim, h.x1, h.y1, h.z1, h.x2, h.y2, h.z2, h.door_x, h.door_y, h.door_z, h.status, "
            + "COALESCE(h.agency_id,0), h.tenant_uuid, COALESCE(p.name,''), h.rent, COALESCE(h.offer_at,0), COALESCE(h.since,0), COALESCE(h.paid_until,0) "
            + "FROM houses h LEFT JOIN v_players p ON p.uuid = h.tenant_uuid ";

    private static House map(java.sql.ResultSet rs) throws SQLException {
        String t = rs.getString(15);
        return new House(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5), rs.getInt(6), rs.getInt(7), rs.getInt(8),
                rs.getInt(9), rs.getInt(10), rs.getInt(11), rs.getInt(12), rs.getString(13), rs.getLong(14), t == null ? null : UUID.fromString(t),
                rs.getString(16), rs.getLong(17), rs.getLong(18), rs.getLong(19), rs.getLong(20));
    }

    private static House house(Connection c, long id) throws SQLException {
        return Sql.one(c, SELECT + "WHERE h.id = ? AND h.deleted_at IS NULL", HouseManager::map, id)
                .orElseThrow(() -> new EconomyException("NOT_FOUND", "Maison introuvable."));
    }

    /** L'acteur est membre de cette agence immobiliere active (ou admin). */
    private static void requireAgent(Connection c, Actor a, long agencyId) throws SQLException {
        PermissionManager.Authority au = PermissionManager.authorize(c, a, agencyId, null, false);
        if (!EMBLEM.equalsIgnoreCase(au.company().emblem() == null ? "" : au.company().emblem().trim()))
            throw new EconomyException("FORBIDDEN", "Réservé aux agences immobilières (emblème IMM).");
        if (au.company().status() != CompanyStatus.ACTIVE) throw new EconomyException("COMPANY_NOT_ACTIVE", "L'agence n'est pas active.");
    }

    private static void free(Connection c, long id) throws SQLException {
        Sql.update(c, "DELETE FROM house_blocks WHERE house_id = ?", id); // ce qu'il a construit fait desormais partie de la maison
        Sql.update(c, "UPDATE houses SET status = 'FREE', agency_id = NULL, tenant_uuid = NULL, rent = 0, offer_at = NULL, since = NULL, paid_until = NULL WHERE id = ?", id);
    }

    private static void notifyAgency(Connection c, long agency, String msg, long now) throws SQLException {
        Optional<String> owner = Sql.one(c, "SELECT owner_uuid FROM companies WHERE id = ?", rs -> rs.getString(1), agency);
        if (owner.isPresent() && owner.get() != null) Records.notify(c, UUID.fromString(owner.get()), "HOUSE", msg, now);
    }

    // ------------------------------------------------------------------ admin

    /** Cree une maison (zone + porte). @return son identifiant */
    public CompletableFuture<Long> create(Actor admin, String name, String dim, int ax, int ay, int az, int bx, int by, int bz, int dx, int dy, int dz) {
        return db.write(c -> {
            if (!admin.admin()) throw new EconomyException("FORBIDDEN", "Réservé aux admins.");
            String n = Validation.text(name, 2, 48, "Nom de la maison");
            int x1 = Math.min(ax, bx), x2 = Math.max(ax, bx), y1 = Math.min(ay, by), y2 = Math.max(ay, by), z1 = Math.min(az, bz), z2 = Math.max(az, bz);
            if ((long) (x2 - x1 + 1) * (y2 - y1 + 1) * (z2 - z1 + 1) > 200_000) throw new EconomyException("TOO_BIG", "Zone trop grande (200 000 blocs au maximum).");
            if (Sql.exists(c, "SELECT 1 FROM houses WHERE deleted_at IS NULL AND dim = ? AND x1 <= ? AND x2 >= ? AND y1 <= ? AND y2 >= ? AND z1 <= ? AND z2 >= ?",
                    dim, x2, x1, y2, y1, z2, z1)) throw new EconomyException("OVERLAP", "Cette zone chevauche une autre maison.");
            long now = System.currentTimeMillis();
            long id = Sql.insert(c, "INSERT INTO houses(name,dim,x1,y1,z1,x2,y2,z2,door_x,door_y,door_z,created_by,created_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    n, dim, x1, y1, z1, x2, y2, z2, dx, dy, dz, admin.id().toString(), now);
            Records.audit(c, admin.id(), "HOUSE_CREATE", "HOUSE", id, n + " " + dim + " " + x1 + "," + y1 + "," + z1 + " -> " + x2 + "," + y2 + "," + z2, now);
            return id;
        });
    }

    public CompletableFuture<Boolean> delete(Actor admin, long id) {
        return db.write(c -> {
            if (!admin.admin()) throw new EconomyException("FORBIDDEN", "Réservé aux admins.");
            House h = house(c, id);
            long now = System.currentTimeMillis();
            if (h.tenant() != null) Records.notify(c, h.tenant(), "HOUSE", "La maison « " + h.name() + " » a été retirée par le Conseil : votre location prend fin.", now);
            Sql.update(c, "UPDATE houses SET deleted_at = ?, status = 'FREE', tenant_uuid = NULL WHERE id = ?", now, id);
            Records.audit(c, admin.id(), "HOUSE_DELETE", "HOUSE", id, h.name(), now);
            return true;
        });
    }

    /** Toutes les maisons (pour la protection en jeu et les listes). */
    public CompletableFuture<List<House>> all() {
        return db.read(c -> Sql.query(c, SELECT + "WHERE h.deleted_at IS NULL ORDER BY h.name, h.id", HouseManager::map));
    }

    /** Membres des agences immobilieres actives : ils peuvent ouvrir les portes pour faire visiter. */
    public CompletableFuture<List<UUID>> agents() {
        return db.read(c -> Sql.query(c, "SELECT DISTINCT e.player_uuid FROM employees e JOIN companies co ON co.id = e.company_id "
                + "WHERE e.fired_at IS NULL AND co.status = 'ACTIVE' AND UPPER(TRIM(COALESCE(co.emblem,''))) = 'IMM'", rs -> UUID.fromString(rs.getString(1))));
    }

    /** Blocs poses par les locataires actuels : maison -> positions (x, y, z). */
    public CompletableFuture<java.util.Map<Long, java.util.Set<Long>>> placedBlocks() {
        return db.read(c -> {
            java.util.Map<Long, java.util.Set<Long>> out = new java.util.HashMap<>();
            Sql.query(c, "SELECT b.house_id, b.x, b.y, b.z FROM house_blocks b JOIN houses h ON h.id = b.house_id WHERE h.status = 'RENTED' AND h.deleted_at IS NULL", rs -> {
                out.computeIfAbsent(rs.getLong(1), k -> new java.util.HashSet<>()).add(pack(rs.getInt(2), rs.getInt(3), rs.getInt(4)));
                return 1;
            });
            return out;
        });
    }

    /** Position compacte (meme codage que BlockPos.asLong). */
    public static long pack(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) y & 0xFFFL);
    }

    public CompletableFuture<Void> placed(long houseId, int x, int y, int z) {
        return db.write(c -> { Sql.update(c, "INSERT OR IGNORE INTO house_blocks(house_id,x,y,z) VALUES (?,?,?,?)", houseId, x, y, z); return null; });
    }

    public CompletableFuture<Void> removed(long houseId, int x, int y, int z) {
        return db.write(c -> { Sql.update(c, "DELETE FROM house_blocks WHERE house_id = ? AND x = ? AND y = ? AND z = ?", houseId, x, y, z); return null; });
    }

    // ------------------------------------------------------------------ agence

    public CompletableFuture<List<House>> forAgency(Actor a, long agencyId) {
        return db.read(c -> {
            requireAgent(c, a, agencyId);
            return Sql.query(c, SELECT + "WHERE h.deleted_at IS NULL ORDER BY h.status = 'FREE' DESC, h.name", HouseManager::map);
        });
    }

    public CompletableFuture<House> get(Actor a, long agencyId, long id) {
        return db.read(c -> { requireAgent(c, a, agencyId); return house(c, id); });
    }

    /** L'agent propose la maison a un joueur pour « rent » ecus par semaine. */
    public CompletableFuture<Void> offer(Actor a, long agencyId, long id, UUID tenant, long rent) {
        return db.write(c -> {
            requireAgent(c, a, agencyId);
            House h = house(c, id);
            if (!"FREE".equals(h.status())) throw new EconomyException("BAD_STATE", "Cette maison n'est pas libre.");
            if (rent <= 0 || rent > MAX_RENT) throw new EconomyException("BAD_AMOUNT", "Loyer invalide (1 à " + Monnaie.ecus(MAX_RENT) + " par semaine).");
            if (!Sql.exists(c, "SELECT 1 FROM players WHERE uuid = ?", tenant.toString())) throw new EconomyException("TARGET_UNKNOWN", "Joueur inconnu.");
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE houses SET status = 'OFFER', agency_id = ?, tenant_uuid = ?, rent = ?, offer_at = ? WHERE id = ?", agencyId, tenant.toString(), rent, now, id);
            Records.audit(c, a.id(), "HOUSE_OFFER", "HOUSE", id, tenant + " loyer=" + rent, now);
            Records.notify(c, tenant, "HOUSE", "Une agence immobilière vous propose la maison « " + h.name() + " » pour " + Monnaie.ecus(rent)
                    + " par semaine (1re semaine à payer à la signature, puis chaque samedi à 22 h). Répondez dans /ceconomy → Ma banque (offre valable 3 jours).", now);
            return null;
        });
    }

    /** L'agent retire une offre ou met fin a une location. */
    public CompletableFuture<Void> end(Actor a, long agencyId, long id) {
        return db.write(c -> {
            requireAgent(c, a, agencyId);
            House h = house(c, id);
            if ("FREE".equals(h.status())) throw new EconomyException("BAD_STATE", "Cette maison est déjà libre.");
            if (h.agencyId() != agencyId && !a.admin()) throw new EconomyException("FORBIDDEN", "Cette location dépend d'une autre agence.");
            long now = System.currentTimeMillis();
            if ("RENTED".equals(h.status())) {
                Sql.update(c, "INSERT INTO house_payments(house_id,tenant,agency_id,amount,status,note,created_at) VALUES (?,?,?,0,'ENDED',?,?)",
                        id, h.tenant().toString(), h.agencyId(), "Fin de location par l'agence", now);
                Records.notify(c, h.tenant(), "HOUSE", "L'agence a mis fin à votre location de « " + h.name() + " ».", now);
            } else if (h.tenant() != null) Records.notify(c, h.tenant(), "HOUSE", "L'offre pour la maison « " + h.name() + " » a été retirée.", now);
            free(c, id);
            Records.audit(c, a.id(), "HOUSE_END", "HOUSE", id, h.name(), now);
            return null;
        });
    }

    // ------------------------------------------------------------------ joueur

    public CompletableFuture<List<House>> mine(UUID player) {
        return db.read(c -> Sql.query(c, SELECT + "WHERE h.deleted_at IS NULL AND h.tenant_uuid = ? AND h.status IN ('OFFER','RENTED') ORDER BY h.id", HouseManager::map, player.toString()));
    }

    /** Le joueur accepte : la 1re semaine est payee tout de suite (jusqu'au prochain samedi 22 h, au moins 24 h). */
    public CompletableFuture<House> accept(Actor a, long id) {
        return db.write(c -> {
            House h = house(c, id);
            if (!"OFFER".equals(h.status()) || !a.id().equals(h.tenant())) throw new EconomyException("BAD_STATE", "Cette offre n'est plus valable.");
            long now = System.currentTimeMillis();
            if (now - h.offerAt() > OFFER_TTL) { free(c, id); throw new EconomyException("EXPIRED", "Cette offre a expiré (3 jours)."); }
            TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("house:first:" + id + ":" + h.offerAt()).getBytes()), TxType.TRANSFER, h.rent(),
                    AccountRef.personal(a.id()), AccountRef.business(h.agencyId()), "Loyer « " + h.name() + " » (1re semaine)", a.id()));
            ZoneId z = zone(c);
            long until = nextBoundary(now, z);
            if (until - now < 24L * 3600_000L) until = Instant.ofEpochMilli(until).atZone(z).plusWeeks(1).toInstant().toEpochMilli();
            Sql.update(c, "UPDATE houses SET status = 'RENTED', since = ?, paid_until = ? WHERE id = ?", now, until, id);
            Sql.update(c, "INSERT INTO house_payments(house_id,tenant,agency_id,amount,status,note,created_at) VALUES (?,?,?,?,'PAID','1re semaine',?)",
                    id, a.id().toString(), h.agencyId(), h.rent(), now);
            notifyAgency(c, h.agencyId(), h.tenantName() + " a signé la location de « " + h.name() + " » (" + Monnaie.ecus(h.rent()) + " par semaine).", now);
            return house(c, id);
        });
    }

    public CompletableFuture<Void> refuse(Actor a, long id) {
        return db.write(c -> {
            House h = house(c, id);
            if (!"OFFER".equals(h.status()) || !a.id().equals(h.tenant())) throw new EconomyException("BAD_STATE", "Cette offre n'est plus valable.");
            long now = System.currentTimeMillis();
            free(c, id);
            notifyAgency(c, h.agencyId(), h.tenantName() + " a refusé la maison « " + h.name() + " ».", now);
            return null;
        });
    }

    /** Le locataire rend la maison (sans remboursement). */
    public CompletableFuture<Void> leave(Actor a, long id) {
        return db.write(c -> {
            House h = house(c, id);
            if (!"RENTED".equals(h.status()) || !a.id().equals(h.tenant())) throw new EconomyException("BAD_STATE", "Vous ne louez pas cette maison.");
            long now = System.currentTimeMillis();
            Sql.update(c, "INSERT INTO house_payments(house_id,tenant,agency_id,amount,status,note,created_at) VALUES (?,?,?,0,'ENDED',?,?)",
                    id, a.id().toString(), h.agencyId(), "Rendue par le locataire", now);
            free(c, id);
            notifyAgency(c, h.agencyId(), h.tenantName() + " a rendu la maison « " + h.name() + " ».", now);
            return null;
        });
    }

    // ------------------------------------------------------------------ loyers du samedi 22 h

    /** A appeler regulierement : preleve les loyers a chaque samedi 22 h passe. @return loyers payes */
    public CompletableFuture<Integer> collect(long now) {
        return db.write(c -> {
            ZoneId z = zone(c);
            Sql.update(c, "UPDATE houses SET status = 'FREE', agency_id = NULL, tenant_uuid = NULL, rent = 0, offer_at = NULL WHERE status = 'OFFER' AND offer_at < ?", now - OFFER_TTL);
            long boundary = lastBoundary(now, z);
            Optional<String> last = Settings.get(c, LAST);
            if (last.isEmpty()) { Settings.set(c, LAST, Long.toString(boundary), "system", now); return 0; }
            if (Long.parseLong(last.get()) >= boundary) return 0;
            int paid = 0;
            for (House h : Sql.query(c, SELECT + "WHERE h.deleted_at IS NULL AND h.status = 'RENTED' AND COALESCE(h.paid_until,0) <= ?", HouseManager::map, boundary)) {
                long bal = Sql.one(c, "SELECT balance FROM personal_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), h.tenant().toString()).orElse(0L);
                if (bal >= h.rent()) {
                    TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("house:rent:" + h.id() + ":" + boundary).getBytes()), TxType.TRANSFER, h.rent(),
                            AccountRef.personal(h.tenant()), AccountRef.business(h.agencyId()), "Loyer « " + h.name() + " »", null));
                    long until = Instant.ofEpochMilli(boundary).atZone(z).plusWeeks(1).toInstant().toEpochMilli();
                    Sql.update(c, "UPDATE houses SET paid_until = ? WHERE id = ?", until, h.id());
                    Sql.update(c, "INSERT INTO house_payments(house_id,tenant,agency_id,amount,status,note,created_at) VALUES (?,?,?,?,'PAID','Loyer de la semaine',?)",
                            h.id(), h.tenant().toString(), h.agencyId(), h.rent(), now);
                    Records.notify(c, h.tenant(), "HOUSE", "Loyer de « " + h.name() + " » payé : " + Monnaie.ecus(h.rent()) + ".", now);
                    paid++;
                } else {
                    Sql.update(c, "INSERT INTO house_payments(house_id,tenant,agency_id,amount,status,note,created_at) VALUES (?,?,?,?,'FAILED','Loyer impayé : droits retirés',?)",
                            h.id(), h.tenant().toString(), h.agencyId(), h.rent(), now);
                    free(c, h.id());
                    Records.notify(c, h.tenant(), "HOUSE", "Loyer de « " + h.name() + " » impayé (" + Monnaie.ecus(h.rent()) + ", solde " + Monnaie.ecus(bal)
                            + ") : vous perdez vos droits sur cette maison.", now);
                    notifyAgency(c, h.agencyId(), "Loyer impayé par " + h.tenantName() + " pour « " + h.name() + " » : la maison est de nouveau libre.", now);
                }
            }
            Settings.set(c, LAST, Long.toString(boundary), "system", now);
            return paid;
        });
    }
}
