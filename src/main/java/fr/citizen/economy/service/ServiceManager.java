package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * Demandes de service : une entreprise demande une quantite d'un objet contre une recompense.
 * Un joueur accepte la demande, apporte les objets au patron ; le patron valide et le joueur recoit un virement
 * du compte de l'entreprise. Le patron confirme la remise lui-meme : le mod ne controle pas l'inventaire.
 * Cycle : OPEN -> ACCEPTED -> PAID, ou CANCELLED (annulee par l'entreprise).
 */
public final class ServiceManager {
    public static final int MAX_OPEN_PER_COMPANY = 30;
    public static final int MAX_ACTIVE_PER_WORKER = 3;
    public static final long MAX_QTY = 100_000L;
    public static final int MAX_NOTE = 80;
    private static final Pattern BLOCK_ID = Pattern.compile("^[a-z0-9_.\\-]+:[a-z0-9_./\\-]+$");

    public record Request(long id, long companyId, String companyName, String blockId, String blockLabel, long qty, long reward, String note,
                          String status, UUID createdBy, String createdByName, UUID worker, String workerName, long createdAt) { }

    private static final String SELECT = "SELECT r.id, r.company_id, co.name, r.block_id, r.block_label, r.qty, r.reward, r.note, r.status, "
            + "r.created_by, cb.name, r.worker_uuid, w.name, r.created_at FROM service_requests r "
            + "JOIN companies co ON co.id = r.company_id JOIN v_players cb ON cb.uuid = r.created_by LEFT JOIN v_players w ON w.uuid = r.worker_uuid ";

    private static final Sql.RowMapper<Request> MAPPER = rs -> new Request(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5),
            rs.getLong(6), rs.getLong(7), rs.getString(8), rs.getString(9), UUID.fromString(rs.getString(10)), rs.getString(11),
            rs.getString(12) == null ? null : UUID.fromString(rs.getString(12)), rs.getString(13), rs.getLong(14));

    private final Database db;
    private final LongSupplier clock;

    public ServiceManager(Database db) { this(db, System::currentTimeMillis); }
    public ServiceManager(Database db, LongSupplier clock) { this.db = db; this.clock = clock; }

    // ------------------------------------------------------------------ lecture

    /** Demandes ouvertes des entreprises actives (tableau public), filtrees par bloc ou entreprise. */
    public CompletableFuture<List<Request>> listOpen(Actor actor, String query, int limit, int offset) {
        return db.read(c -> {
            String q = query == null ? "" : query.trim().toLowerCase().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            String like = "%" + q + "%";
            return Sql.query(c, SELECT + "WHERE r.status = 'OPEN' AND co.status = 'ACTIVE' AND (LOWER(r.block_label) LIKE ? ESCAPE '\\' "
                            + "OR LOWER(r.block_id) LIKE ? ESCAPE '\\' OR LOWER(co.name) LIKE ? ESCAPE '\\') ORDER BY r.id DESC LIMIT ? OFFSET ?",
                    MAPPER, like, like, like, Math.max(1, Math.min(limit, 100)), Math.max(0, offset));
        });
    }

    /** Services pris par le joueur (en cours) et les derniers payes. */
    public CompletableFuture<List<Request>> mine(Actor actor) {
        return db.read(c -> Sql.query(c, SELECT + "WHERE r.worker_uuid = ? AND r.status IN ('ACCEPTED','PAID') "
                + "ORDER BY CASE r.status WHEN 'ACCEPTED' THEN 0 ELSE 1 END, r.id DESC LIMIT 15", MAPPER, actor.id()));
    }

    /** Demandes de l'entreprise (membres, admin et Conseil). */
    public CompletableFuture<List<Request>> forCompany(Actor actor, long companyId) {
        return db.read(c -> {
            PermissionManager.authorize(c, actor, companyId, null, false);
            return Sql.query(c, SELECT + "WHERE r.company_id = ? ORDER BY CASE r.status WHEN 'ACCEPTED' THEN 0 WHEN 'OPEN' THEN 1 ELSE 2 END, r.id DESC LIMIT 60",
                    MAPPER, companyId);
        });
    }

    public CompletableFuture<Request> get(Actor actor, long id) {
        return db.read(c -> {
            Request r = load(c, id);
            boolean involved = actor.id().equals(r.worker()) || actor.id().equals(r.createdBy());
            if (!involved && !r.status().equals("OPEN")) PermissionManager.authorize(c, actor, r.companyId(), null, false);
            return r;
        });
    }

    private static Request load(Connection c, long id) throws SQLException {
        return Sql.one(c, SELECT + "WHERE r.id = ?", MAPPER, id).orElseThrow(() -> new EconomyException("NOT_FOUND", "Demande de service introuvable."));
    }

    // ------------------------------------------------------------------ demande

    public CompletableFuture<Long> create(Actor actor, long companyId, String blockId, String blockLabel, long qty, long reward, String note) {
        return db.write(c -> {
            PermissionManager.authorize(c, actor, companyId, Permission.MANAGE_FINANCES, true);
            String id = blockId == null ? "" : blockId.trim();
            if (!BLOCK_ID.matcher(id).matches()) throw new EconomyException("BAD_BLOCK", "Objet invalide.");
            String label = Validation.text(blockLabel, 1, 60, "Nom du bloc");
            if (qty < 1 || qty > MAX_QTY) throw new EconomyException("BAD_QTY", "Quantité invalide (1 à " + MAX_QTY + ").");
            if (reward < 1 || reward > Validation.MAX_AMOUNT) throw new EconomyException("BAD_AMOUNT", "Récompense invalide.");
            String n = Validation.optional(note, MAX_NOTE, "Précision");
            if (Sql.scalar(c, "SELECT COUNT(*) FROM service_requests WHERE company_id = ? AND status IN ('OPEN','ACCEPTED')", companyId) >= MAX_OPEN_PER_COMPANY)
                throw new EconomyException("SERVICE_LIMIT", "Trop de demandes en cours (" + MAX_OPEN_PER_COMPANY + " maximum).");
            // la caisse doit couvrir toutes les recompenses promises, pour ne jamais promettre ce qu'on ne peut pas payer
            long promised = Sql.scalar(c, "SELECT COALESCE(SUM(reward),0) FROM service_requests WHERE company_id = ? AND status IN ('OPEN','ACCEPTED')", companyId);
            long balance = Sql.scalar(c, "SELECT balance FROM business_accounts WHERE company_id = ?", companyId);
            if (promised + reward > balance)
                throw new EconomyException("INSUFFICIENT_FUNDS", "La caisse de l'entreprise (" + fr.citizen.economy.service.Monnaie.ecus(balance) + ") ne couvre pas toutes les récompenses promises ("
                        + fr.citizen.economy.service.Monnaie.ecus((promised + reward)) + " avec cette demande).");
            long now = clock.getAsLong();
            long rid = Sql.insert(c, "INSERT INTO service_requests(company_id,block_id,block_label,qty,reward,note,status,created_by,created_at) VALUES (?,?,?,?,?,?,'OPEN',?,?)",
                    companyId, id, label, qty, reward, n, actor.id(), now);
            Records.audit(c, actor.id(), "SERVICE_CREATED", "service", rid, qty + " × " + label + " contre " + fr.citizen.economy.service.Monnaie.ecus(reward), now);
            return rid;
        });
    }

    /** Un joueur prend la demande. */
    public CompletableFuture<Request> accept(Actor actor, long id) {
        return db.write(c -> {
            Request r = load(c, id);
            String status = Sql.one(c, "SELECT status FROM companies WHERE id = ?", rs -> rs.getString(1), r.companyId()).orElse("");
            if (!status.equals("ACTIVE")) throw new EconomyException("COMPANY_NOT_ACTIVE", "L'entreprise n'est pas active.");
            if (!r.status().equals("OPEN")) throw new EconomyException("SERVICE_TAKEN", "Cette demande n'est plus disponible.");
            if (actor.id().equals(r.createdBy())) throw new EconomyException("FORBIDDEN", "Vous ne pouvez pas accepter votre propre demande.");
            if (Sql.scalar(c, "SELECT COUNT(*) FROM service_requests WHERE worker_uuid = ? AND status = 'ACCEPTED'", actor.id()) >= MAX_ACTIVE_PER_WORKER)
                throw new EconomyException("SERVICE_LIMIT", "Vous avez déjà " + MAX_ACTIVE_PER_WORKER + " services en cours : terminez-en un avant d'en prendre un autre.");
            long now = clock.getAsLong();
            if (Sql.update(c, "UPDATE service_requests SET status = 'ACCEPTED', worker_uuid = ?, accepted_at = ? WHERE id = ? AND status = 'OPEN'", actor.id(), now, id) != 1)
                throw new EconomyException("SERVICE_TAKEN", "Cette demande vient d'être prise par quelqu'un d'autre.");
            Records.audit(c, actor.id(), "SERVICE_ACCEPTED", "service", id, r.qty() + " × " + r.blockLabel(), now);
            notifyBosses(c, r, "SERVICE", PlayerManager.displayName(c, actor.id()) + " a accepté la demande de service n°" + id + " (" + r.qty() + " × " + r.blockLabel()
                    + ") : il vous apportera les objets, validez-la ensuite.", now);
            return load(c, id);
        });
    }

    /** Le joueur renonce : la demande redevient ouverte. */
    public CompletableFuture<Void> release(Actor actor, long id) {
        return db.write(c -> {
            Request r = load(c, id);
            if (!r.status().equals("ACCEPTED") || !actor.id().equals(r.worker()))
                throw new EconomyException("FORBIDDEN", "Vous n'avez pas cette demande en cours.");
            long now = clock.getAsLong();
            Sql.update(c, "UPDATE service_requests SET status = 'OPEN', worker_uuid = NULL, accepted_at = NULL WHERE id = ?", id);
            Records.audit(c, actor.id(), "SERVICE_RELEASED", "service", id, "", now);
            notifyBosses(c, r, "SERVICE", PlayerManager.displayName(c, actor.id()) + " a abandonné la demande de service n°" + id + " (" + r.qty() + " × " + r.blockLabel() + ") : elle est de nouveau ouverte.", now);
            return null;
        });
    }

    // ------------------------------------------------------------------ cote patron

    /** Le patron a recu les objets : virement de l'entreprise vers le joueur. Tout ou rien (si le paiement echoue, la demande reste acceptee). */
    public CompletableFuture<TxResult> validate(Actor actor, long id) {
        return db.write(c -> {
            Request r = load(c, id);
            PermissionManager.authorize(c, actor, r.companyId(), Permission.MANAGE_FINANCES, true);
            if (!r.status().equals("ACCEPTED") || r.worker() == null) throw new EconomyException("BAD_STATE", "Cette demande n'a pas été acceptée par un joueur.");
            if (actor.id().equals(r.worker())) throw new EconomyException("FORBIDDEN", "Vous ne pouvez pas valider votre propre service.");
            long now = clock.getAsLong();
            TxResult tx = TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("service:" + id).getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    TxType.TRANSFER, r.reward(), AccountRef.business(r.companyId()), AccountRef.personal(r.worker()),
                    "Service n°" + id + " : " + r.qty() + " × " + r.blockLabel(), actor.id()));
            Sql.update(c, "UPDATE service_requests SET status = 'PAID', closed_at = ?, paid_tx_id = ? WHERE id = ?", now, tx.id(), id);
            Records.audit(c, actor.id(), "SERVICE_PAID", "service", id, fr.citizen.economy.service.Monnaie.ecus(r.reward()), now);
            Records.notify(c, r.worker(), "SERVICE", "« " + r.companyName() + " » a validé votre service n°" + id + " (" + r.qty() + " × " + r.blockLabel() + ") : "
                    + fr.citizen.economy.service.Monnaie.ecus(r.reward()) + " versés sur votre compte.", now);
            return tx;
        });
    }

    /** Annulation par l'entreprise (demande ouverte ou deja acceptee). */
    public CompletableFuture<Void> cancel(Actor actor, long id) {
        return db.write(c -> {
            Request r = load(c, id);
            PermissionManager.authorize(c, actor, r.companyId(), Permission.MANAGE_FINANCES, false);
            if (!r.status().equals("OPEN") && !r.status().equals("ACCEPTED")) throw new EconomyException("BAD_STATE", "Cette demande est déjà terminée.");
            long now = clock.getAsLong();
            Sql.update(c, "UPDATE service_requests SET status = 'CANCELLED', closed_at = ? WHERE id = ?", now, id);
            Records.audit(c, actor.id(), "SERVICE_CANCELLED", "service", id, "", now);
            if (r.worker() != null)
                Records.notify(c, r.worker(), "SERVICE", "« " + r.companyName() + " » a annulé la demande de service n°" + id + " (" + r.qty() + " × " + r.blockLabel() + ").", now);
            return null;
        });
    }

    /** Previent celui qui a publie la demande et les patrons (proprietaire, gerants) de l'entreprise. */
    private static void notifyBosses(Connection c, Request r, String type, String message, long now) throws SQLException {
        List<UUID> to = new ArrayList<>();
        to.add(r.createdBy());
        for (String u : Sql.query(c, "SELECT player_uuid FROM employees WHERE company_id = ? AND fired_at IS NULL AND role IN ('OWNER','MANAGER')", rs -> rs.getString(1), r.companyId())) {
            UUID id = UUID.fromString(u);
            if (!to.contains(id)) to.add(id);
        }
        for (UUID id : to) Records.notify(c, id, type, message, now);
    }
}
