package fr.citizen.economy.service;

/** Monnaie du royaume : l'écu. */
public final class Monnaie {
    private Monnaie() {}

    /** « 1 écu », « 250 écus » (singulier pour 0 et 1). */
    public static String ecus(Object montant) {
        boolean pluriel = !(montant instanceof Number n) || Math.abs(n.doubleValue()) > 1;
        return montant + (pluriel ? " écus" : " écu");
    }
}
