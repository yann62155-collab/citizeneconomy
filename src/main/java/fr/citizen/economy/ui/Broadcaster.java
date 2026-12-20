package fr.citizen.economy.ui;

/** Diffusion dans le chat du serveur (implémentée côté NeoForge ; rien à faire dans les tests). */
public interface Broadcaster {
    /** Une annonce publique vient d'être publiée par une entreprise. */
    void publicAnnouncement(String companyName, String category, String title, String body);

    /** Une maison de l'Académie gagne (ou perd) des points : annonce en haut de l'écran de tous les joueurs. */
    default void housePoints(String academy, String house, String color, long amount, String reason, java.util.List<String> students) { }

    Broadcaster NONE = (company, category, title, body) -> { };
}
