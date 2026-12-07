package fr.citizen.economy.ui;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Catalogue des blocs du serveur (vanilla et mods) proposes pour les demandes de service.
 * Fourni par la plateforme (registre du jeu) ; les tests en donnent un faux. Appels bloquants autorises.
 */
public interface ItemCatalog {
    record Entry(String id, String label) { }

    /** Blocs dont l'identifiant ou le nom contient tous les mots de la recherche (vide = tous), tries par nom. */
    List<Entry> search(String query, int limit, int offset);

    Optional<Entry> get(String id);

    boolean available();

    ItemCatalog NONE = new ItemCatalog() {
        public List<Entry> search(String query, int limit, int offset) { return List.of(); }
        public Optional<Entry> get(String id) { return Optional.empty(); }
        public boolean available() { return false; }
    };

    /** "minecraft:oak_log" -> "Oak Log" ; un bloc de mod garde son mod : "Butcher Table (citizenchasse)". */
    static String label(String id) {
        int i = id.indexOf(':');
        String ns = i < 0 ? "minecraft" : id.substring(0, i), path = i < 0 ? id : id.substring(i + 1);
        StringBuilder b = new StringBuilder();
        for (String w : path.replace('/', ' ').replace('_', ' ').trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(w.substring(0, 1).toUpperCase(Locale.ROOT)).append(w.substring(1));
        }
        return ns.equals("minecraft") ? b.toString() : b + " (" + ns + ")";
    }
}
