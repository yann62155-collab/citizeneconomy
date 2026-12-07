package fr.citizen.economy.service;

import fr.citizen.economy.domain.Actor;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/** Annuaire des joueurs connus (necessaire pour cibler un joueur par pseudo, meme hors ligne). */
public final class PlayerManager {
    /** Nom affiche quand un joueur n'a pas encore de fiche de recensement. */
    public static final String NO_CARD = "Citoyen sans fiche";

    /** name = pseudo Minecraft (usage technique uniquement) ; ce qu'on montre aux joueurs est le nom RP (displayName). */
    public record PlayerRef(UUID uuid, String name) { }
    public record PlayerRow(UUID uuid, String name, long firstSeen, long lastSeen, long balance) { }

    private final Database db;

    public PlayerManager(Database db) { this.db = db; }

    public CompletableFuture<Void> touch(Actor a) {
        return db.write(c -> { Records.touchPlayer(c, a.id(), a.name(), System.currentTimeMillis()); return null; });
    }

    public CompletableFuture<Optional<PlayerRef>> findByUuid(UUID uuid) {
        return db.read(c -> Sql.one(c, "SELECT uuid, name FROM players WHERE uuid = ?",
                rs -> new PlayerRef(UUID.fromString(rs.getString(1)), rs.getString(2)), uuid.toString()));
    }

    public CompletableFuture<Optional<PlayerRef>> findByName(String name) {
        return db.read(c -> Sql.one(c, "SELECT uuid, name FROM players WHERE name = ? COLLATE NOCASE ORDER BY last_seen DESC LIMIT 1",
                rs -> new PlayerRef(UUID.fromString(rs.getString(1)), rs.getString(2)), name == null ? "" : name.trim()));
    }

    /** Nom RP (« Prénom Nom » du recensement) : c'est le seul nom montré aux joueurs. */
    public CompletableFuture<String> displayName(UUID uuid) {
        return db.read(c -> displayName(c, uuid));
    }

    static String displayName(Connection c, UUID uuid) throws SQLException {
        return Sql.one(c, "SELECT name FROM v_players WHERE uuid = ?", rs -> rs.getString(1), uuid.toString()).orElse(NO_CARD);
    }

    /** Citoyens (hors personnages ranges) dont le nom RP est exactement « Prénom Nom », sans tenir compte de la casse. */
    public CompletableFuture<List<PlayerRef>> findByRpName(String name) {
        String n = name == null ? "" : name.trim().replaceAll("\\s+", " ");
        if (n.isEmpty() || n.equalsIgnoreCase(NO_CARD)) return CompletableFuture.completedFuture(List.of());
        return db.read(c -> Sql.query(c, "SELECT uuid, mc_name FROM v_players WHERE name = ? COLLATE NOCASE "
                        + "AND mc_name NOT LIKE '%(personnage rangé)%' AND mc_name NOT LIKE '%echange%' ORDER BY last_seen DESC LIMIT 5",
                rs -> new PlayerRef(UUID.fromString(rs.getString(1)), rs.getString(2)), n));
    }

    /** Tous les joueurs connus, les plus recents d'abord (pour rapprocher les pseudos Discord). */
    public CompletableFuture<List<PlayerRef>> allPlayers() {
        return db.read(c -> Sql.query(c, "SELECT uuid, name FROM players ORDER BY last_seen DESC LIMIT 20000",
                rs -> new PlayerRef(UUID.fromString(rs.getString(1)), rs.getString(2))));
    }

    public CompletableFuture<List<PlayerRow>> list(Actor admin, int limit, int offset) {
        return db.read(c -> {
            PermissionManager.requireAdmin(admin);
            return Sql.query(c, "SELECT p.uuid, p.admin_name, p.first_seen, p.last_seen, COALESCE(a.balance,0) FROM v_players p "
                    + "LEFT JOIN personal_accounts a ON a.player_uuid = p.uuid ORDER BY p.name LIMIT ? OFFSET ?",
                    rs -> new PlayerRow(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)),
                    Math.max(1, Math.min(limit, 100)), Math.max(0, offset));
        });
    }
}
