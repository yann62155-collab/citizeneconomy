package fr.citizen.economy.api;

import fr.citizen.economy.CitizenEconomy;
import fr.citizen.economy.platform.EconomyRuntime;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Plusieurs personnages par compte (mod Citizen Personnage).
 * Le personnage joue garde ses donnees sous l'UUID du compte Minecraft ; chaque autre personnage
 * les garde sous son propre identifiant. Changer de personnage = ranger les donnees du compte sous
 * l'identifiant de l'ancien personnage, puis remettre celles du nouveau sous l'UUID du compte.
 * Concerne tout ce qui est lie au joueur : banque, entreprises (patron, gerant, employe), demandes,
 * recensement, employe de la couronne, factures, notifications, historique...
 */
public final class Personnages {
    private Personnages() { }

    /**
     * @param compte  UUID du compte Minecraft
     * @param ancien  identifiant du personnage qu'on quitte (ses donnees y sont rangees)
     * @param nouveau identifiant du personnage qu'on prend (ses donnees reviennent sur le compte ; vide = nouveau personnage)
     * @param nomCompte pseudo du compte (pour la table des joueurs)
     */
    public static CompletableFuture<Void> changer(UUID compte, UUID ancien, UUID nouveau, String nomCompte) {
        EconomyRuntime rt = EconomyRuntime.current();
        if (rt == null) return CompletableFuture.failedFuture(new IllegalStateException("Citizen Economy n'est pas démarré"));
        String c = compte.toString(), a = ancien.toString(), n = nouveau.toString();
        return rt.db().write(conn -> {
            long now = System.currentTimeMillis();
            ensurePlayer(conn, c, nomCompte, now);
            ensurePlayer(conn, a, nomCompte + " (personnage rangé)", now);
            ensurePlayer(conn, n, nomCompte + " (personnage rangé)", now);
            swap(conn, c, a, now);   // le compte -> rangement de l'ancien personnage
            swap(conn, c, n, now);   // rangement du nouveau personnage -> le compte
            return null;
        }).thenRun(() -> {
            rt.refreshCensusNow();
            CitizenEconomy.LOGGER.info("Changement de personnage pour {} : {} -> {}", nomCompte, a, n);
        });
    }

    private static void ensurePlayer(Connection c, String uuid, String name, long now) throws SQLException {
        try (PreparedStatement ps = c.prepareStatement(
                "INSERT OR IGNORE INTO players(uuid, name, first_seen, last_seen) VALUES (?, ?, ?, ?)")) {
            ps.setString(1, uuid);
            ps.setString(2, name);
            ps.setLong(3, now);
            ps.setLong(4, now);
            ps.executeUpdate();
        }
    }

    /** Echange toutes les valeurs egales a a et b dans toutes les colonnes texte (sauf la table des joueurs). */
    static void swap(Connection c, String a, String b, long now) throws SQLException {
        if (a.equals(b)) return;
        String tmp = UUID.randomUUID().toString();
        ensurePlayer(c, tmp, "echange", now);
        List<String[]> columns = textColumns(c);
        replace(c, columns, a, tmp);
        replace(c, columns, b, a);
        replace(c, columns, tmp, b);
        try (PreparedStatement ps = c.prepareStatement("DELETE FROM players WHERE uuid = ?")) {
            ps.setString(1, tmp);
            ps.executeUpdate();
        }
    }

    private static void replace(Connection c, List<String[]> columns, String from, String to) throws SQLException {
        for (String[] tc : columns) {
            try (PreparedStatement ps = c.prepareStatement(
                    "UPDATE \"" + tc[0] + "\" SET \"" + tc[1] + "\" = ? WHERE \"" + tc[1] + "\" = ?")) {
                ps.setString(1, to);
                ps.setString(2, from);
                ps.executeUpdate();
            }
        }
    }

    private static List<String[]> textColumns(Connection c) throws SQLException {
        List<String> tables = new ArrayList<>();
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'")) {
            while (rs.next()) {
                String t = rs.getString(1);
                if (!t.equals("players") && !t.equals("schema_version") && !t.equals("settings")) tables.add(t);
            }
        }
        List<String[]> out = new ArrayList<>();
        for (String t : tables) {
            try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(\"" + t + "\")")) {
                while (rs.next()) {
                    String col = rs.getString("name");
                    String type = rs.getString("type");
                    if (type != null && type.toUpperCase().contains("TEXT")) out.add(new String[]{t, col});
                }
            }
        }
        return out;
    }
}
