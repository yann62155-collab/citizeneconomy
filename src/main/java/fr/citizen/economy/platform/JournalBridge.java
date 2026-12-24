package fr.citizen.economy.platform;

import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;

/**
 * Onglet « Journal » : ouvre l'ecran du mod Citizen Journal. Pas de dependance de compilation :
 * le mod est appele par reflexion et son absence est un cas normal.
 */
public final class JournalBridge {
    private static final String API = "fr.citizen.journal.api.JournalApi";

    private JournalBridge() { }

    /** @param companyId journal a ouvrir en redaction, -1 = kiosque. @return null si l'ecran s'ouvre, sinon le message a afficher. */
    public static String open(ServerPlayer player, long companyId) {
        final Class<?> api;
        try { api = Class.forName(API); }
        catch (ClassNotFoundException | LinkageError e) { return "Le journal n'est pas installé sur le serveur (mod Citizen Journal)."; }
        try {
            Method m = api.getMethod("ouvrir", ServerPlayer.class, long.class);
            Object r = m.invoke(null, player, companyId);
            return r instanceof String s && !s.isBlank() ? s : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return "Impossible d'ouvrir le journal (" + e.getClass().getSimpleName() + ").";
        }
    }
}
