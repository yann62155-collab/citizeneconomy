package fr.citizen.economy.ui;

import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Articles du mod Citizen Journal (1.2.0 ou plus) pour les ecrans « Journal » de l'economie, en jeu et sur le panneau web.
 * Pas de dependance de compilation : appel par reflexion ; une absence ou une erreur devient IllegalStateException avec un message lisible.
 * Appels bloquants.
 */
final class JournalWeb {
    private static final String API = "fr.citizen.journal.api.JournalApi";

    private JournalWeb() { }

    private static Object call(String name, Class<?>[] types, Object... args) {
        final Class<?> api;
        try { api = Class.forName(API); }
        catch (ClassNotFoundException | LinkageError e) { throw new IllegalStateException("Le journal n'est pas installé sur le serveur (mod Citizen Journal)."); }
        try {
            return api.getMethod(name, types).invoke(null, args);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause() == null ? e : e.getCause();
            throw new IllegalStateException(c.getMessage() == null ? c.toString() : c.getMessage());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Citizen Journal est trop ancien : installez la version 1.2.0 ou plus.");
        }
    }

    /** id, titre, rubrique, statut, auteur, modifié, publié, réactions, écus, erreur Discord. */
    @SuppressWarnings("unchecked")
    static List<String[]> articles(long companyId) {
        return (List<String[]>) call("articles", new Class<?>[]{long.class}, companyId);
    }

    /** Ligne 0 : titre, sous-titre, rubrique, auteur, statut ; puis type, texte, personne, réponse, image. */
    @SuppressWarnings("unchecked")
    static List<String[]> article(long companyId, long articleId) {
        return (List<String[]>) call("article", new Class<?>[]{long.class, long.class}, companyId, articleId);
    }

    /** publier / brouillon / supprimer. @return le message à afficher */
    static String action(long companyId, long articleId, String action, String byName, UUID by, boolean manager) {
        return (String) call("action", new Class<?>[]{long.class, long.class, String.class, String.class, UUID.class, boolean.class},
                companyId, articleId, action, byName, by, manager);
    }

    /** Nouvel article en brouillon. @return son identifiant */
    static long creer(long companyId, String companyName, String authorName, UUID author) {
        return (Long) call("creer", new Class<?>[]{long.class, String.class, String.class, UUID.class}, companyId, companyName, authorName, author);
    }

    /** meta, ajouter, bloc, monter, descendre, retirer, proposer. @return le message à afficher */
    static String modifier(long companyId, long articleId, String op, Map<String, String> args) {
        return (String) call("modifier", new Class<?>[]{long.class, long.class, String.class, Map.class}, companyId, articleId, op, args);
    }

    /** Image d'un bloc image. @return le message à afficher */
    static String image(long companyId, long articleId, int index, byte[] data) {
        return (String) call("image", new Class<?>[]{long.class, long.class, int.class, byte[].class}, companyId, articleId, index, data);
    }

    /** PNG d'une image du journal, null si elle n'est pas à lui. */
    static byte[] imageData(long companyId, String imageId) {
        return (byte[]) call("imageData", new Class<?>[]{long.class, String.class}, companyId, imageId);
    }
}
