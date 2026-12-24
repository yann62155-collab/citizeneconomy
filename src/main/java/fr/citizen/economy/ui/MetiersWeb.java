package fr.citizen.economy.ui;

import java.util.List;

/** Metier d'une entreprise et objets de ce metier, lus dans Citizen Metiers (1.14.0 ou plus) par reflexion. */
final class MetiersWeb {
    private static final String API = "fr.citizen.metiers.api.MetiersApi";

    private MetiersWeb() { }

    private static Object call(String name, Class<?>[] types, Object... args) {
        try { return Class.forName(API).getMethod(name, types).invoke(null, args); }
        catch (ReflectiveOperationException | LinkageError e) { return null; }
    }

    static boolean available() { return call("version", new Class<?>[0]) != null; }

    /** Metier de l'entreprise, ou null (aucun metier reserve, ou Citizen Metiers absent). */
    static String metier(String matricule, String name, String sector, String emblem) {
        return (String) call("metierOf", new Class<?>[]{String.class, String.class, String.class, String.class}, matricule, name, sector, emblem);
    }

    static String metierName(String metier) {
        Object n = call("metierName", new Class<?>[]{String.class}, metier);
        return n == null ? metier : (String) n;
    }

    /** Identifiants des objets reserves a ce metier, tries. */
    @SuppressWarnings("unchecked")
    static List<String> objets(String metier) {
        Object o = call("objets", new Class<?>[]{String.class}, metier);
        return o == null ? List.of() : (List<String>) o;
    }
}
