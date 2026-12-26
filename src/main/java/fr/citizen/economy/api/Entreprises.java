package fr.citizen.economy.api;

import fr.citizen.economy.domain.AccountRef;
import fr.citizen.economy.domain.TxRequest;
import fr.citizen.economy.domain.TxResult;
import fr.citizen.economy.domain.TxType;
import fr.citizen.economy.platform.EconomyRuntime;
import fr.citizen.economy.service.TransactionManager;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * API publique des entreprises, appelee par reflexion par les autres mods Citizen (ex. Citizen Journal).
 * Uniquement des types Java simples. Les appels touchent la base : a lancer hors du thread serveur.
 */
public final class Entreprises {
    private Entreprises() { }

    private static EconomyRuntime rt() {
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt == null) throw new IllegalStateException("Citizen Economy n'est pas démarré");
        return rt;
    }

    /**
     * Entreprises actives d'un emblème dont le joueur est membre.
     * @return lignes { id, nom, matricule, role (OWNER / MANAGER / EMPLOYEE) }
     */
    public static List<String[]> membreDe(UUID player, String emblem) {
        return rt().db().read(c -> {
            List<String[]> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT co.id, co.name, COALESCE(co.matricule, ''), e.role FROM employees e JOIN companies co ON co.id = e.company_id "
                  + "WHERE e.player_uuid = ? AND e.fired_at IS NULL AND co.status = 'ACTIVE' AND upper(COALESCE(co.emblem, '')) = ? ORDER BY co.name")) {
                ps.setString(1, player.toString());
                ps.setString(2, emblem == null ? "" : emblem.trim().toUpperCase(java.util.Locale.ROOT));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new String[]{Long.toString(rs.getLong(1)), rs.getString(2), rs.getString(3), rs.getString(4)});
                }
            }
            return out;
        }).join();
    }

    /**
     * Grades du joueur pour Citizen Metiers : une ligne par entreprise active
     * { matricule, niveau (0 apprenti, 1 employe, 2 confirme / gerant / patron), objets apprenti (virgules), objets employe, choisi (1/0) }.
     * « choisi » = 0 : le patron n'a encore rien choisi, aucun grade n'est bride.
     */
    public static List<String[]> grades(UUID player) {
        return rt().db().read(c -> fr.citizen.economy.service.GradeManager.forPlayer(c, player)).join();
    }

    /** Élève d'une Académie active : Citizen Métiers le laisse exercer tous les métiers. */
    public static boolean estEleve(UUID player) {
        return rt().db().read(c -> fr.citizen.economy.service.AcademyCoinManager.isStudent(c, player)).join();
    }

    /** Toutes les entreprises actives d'un emblème : lignes { id, nom, matricule }. */
    public static List<String[]> parEmbleme(String emblem) {
        return rt().db().read(c -> {
            List<String[]> out = new ArrayList<>();
            try (PreparedStatement ps = c.prepareStatement(
                    "SELECT id, name, COALESCE(matricule, '') FROM companies WHERE status = 'ACTIVE' AND upper(COALESCE(emblem, '')) = ? ORDER BY name")) {
                ps.setString(1, emblem == null ? "" : emblem.trim().toUpperCase(java.util.Locale.ROOT));
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) out.add(new String[]{Long.toString(rs.getLong(1)), rs.getString(2), rs.getString(3)});
                }
            }
            return out;
        }).join();
    }

    /** Nom de l'entreprise, ou null si elle n'existe pas. */
    public static String nom(long companyId) {
        return rt().db().read(c -> {
            try (PreparedStatement ps = c.prepareStatement("SELECT name FROM companies WHERE id = ?")) {
                ps.setLong(1, companyId);
                try (ResultSet rs = ps.executeQuery()) { return rs.next() ? rs.getString(1) : null; }
            }
        }).join();
    }

    /**
     * Credite le compte professionnel d'une entreprise (argent cree par le serveur, ex. recompense).
     * Idempotent : la meme cle ne paie qu'une seule fois, meme apres un redemarrage.
     * Le patron recoit une notification. Refuse pour une entreprise fermee ou inconnue.
     * @return true si l'argent a ete verse maintenant, false si cette cle avait deja ete payee
     */
    public static CompletableFuture<Boolean> crediter(long companyId, long amount, String cle, String description) {
        EconomyRuntime rt = rt();
        UUID tx = UUID.nameUUIDFromBytes(("credit:" + cle).getBytes(StandardCharsets.UTF_8));
        String desc = description == null ? "" : (description.length() > 200 ? description.substring(0, 199) + "…" : description);
        return rt.db().write(c -> {
            String[] co = company(c, companyId);
            if (co == null) throw new IllegalArgumentException("Entreprise introuvable : " + companyId);
            if ("CLOSED".equals(co[1])) throw new IllegalArgumentException("Entreprise fermée : " + co[0]);
            TxResult r = TransactionManager.apply(c, new TxRequest(tx, TxType.ADJUSTMENT, amount, AccountRef.cash(), AccountRef.business(companyId), desc, null));
            if (!r.replayed() && co[2] != null) {
                try (PreparedStatement ps = c.prepareStatement("INSERT INTO notifications(player_uuid,type,message,created_at) VALUES (?,?,?,?)")) {
                    ps.setString(1, co[2]);
                    ps.setString(2, "COMPANY_CREDIT");
                    ps.setString(3, "« " + co[0] + " » a reçu " + amount + (amount <= 1 ? " écu" : " écus") + " : " + desc);
                    ps.setLong(4, System.currentTimeMillis());
                    ps.executeUpdate();
                }
            }
            return !r.replayed();
        });
    }

    /** { nom, statut, patron } ou null */
    private static String[] company(Connection c, long id) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement("SELECT name, status, owner_uuid FROM companies WHERE id = ?")) {
            ps.setLong(1, id);
            try (ResultSet rs = ps.executeQuery()) { return rs.next() ? new String[]{rs.getString(1), rs.getString(2), rs.getString(3)} : null; }
        }
    }
}
