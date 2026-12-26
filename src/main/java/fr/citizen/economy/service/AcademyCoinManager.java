package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Pieces academiques. Chaque eleve d'une Academie active recoit une piece par heure de jeu (minutes connectees cumulees,
 * conservees entre deux connexions). L'eleve les echange a la banque ; le banquier les rachete depuis son inventaire
 * et la banque recoit VALUE ecus par piece (argent cree par le serveur).
 */
public final class AcademyCoinManager {
    public static final String ITEM = "citizeneconomy:piece_academique";
    /** credite a la banque par piece rachetee : 20 rendus a l'eleve + 2 de commission */
    public static final long VALUE = 22;
    public static final long STUDENT_PRICE = 20;
    public static final int MINUTES_PER_COIN = 60;
    public static final int MAX_PER_BUYBACK = 10_000;

    public record Progress(int minutes, long coinsTotal) { }

    private final Database db;

    public AcademyCoinManager(Database db) { this.db = db; }

    /**
     * Une minute de jeu pour les joueurs connectes : seuls les eleves actifs d'une Academie active comptent.
     * @return un identifiant par piece gagnee (un joueur peut apparaitre plusieurs fois)
     */
    public CompletableFuture<List<UUID>> minute(Collection<UUID> online, long now) {
        return db.write(c -> {
            List<UUID> earned = new ArrayList<>();
            for (UUID p : online) {
                if (!isStudent(c, p)) continue;
                String id = p.toString();
                Sql.update(c, "INSERT INTO academy_playtime(player_uuid,minutes,coins_total,updated_at) VALUES (?,0,0,?) ON CONFLICT(player_uuid) DO NOTHING", id, now);
                Sql.update(c, "UPDATE academy_playtime SET minutes = minutes + 1, updated_at = ? WHERE player_uuid = ?", now, id);
                long m = Sql.scalar(c, "SELECT minutes FROM academy_playtime WHERE player_uuid = ?", id);
                if (m >= MINUTES_PER_COIN) {
                    Sql.update(c, "UPDATE academy_playtime SET minutes = minutes - ?, coins_total = coins_total + 1 WHERE player_uuid = ?", MINUTES_PER_COIN, id);
                    earned.add(p);
                }
            }
            return earned;
        });
    }

    public static boolean isStudent(Connection c, UUID p) throws SQLException {
        return Sql.exists(c, "SELECT 1 FROM academy_students s JOIN companies co ON co.id = s.company_id "
                + "WHERE s.player_uuid = ? AND s.removed_at IS NULL AND co.status = 'ACTIVE' AND UPPER(TRIM(co.emblem)) = 'ACA'", p.toString());
    }

    /** Avancement de l'eleve vers sa prochaine piece, ou null s'il n'est pas eleve. */
    public CompletableFuture<Progress> progress(UUID p) {
        return db.read(c -> {
            if (!isStudent(c, p)) return null;
            return Sql.one(c, "SELECT minutes, coins_total FROM academy_playtime WHERE player_uuid = ?", rs -> new Progress(rs.getInt(1), rs.getLong(2)), p.toString())
                    .orElse(new Progress(0, 0));
        });
    }

    /** Le banquier peut-il racheter ? Droit « Ouvrir les comptes » ou « Gérer les finances » de la banque. */
    private static long requireBanker(Connection c, Actor a) throws SQLException {
        long bank = SavingsManager.bankId(c).orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        try { PermissionManager.authorize(c, a, bank, Permission.OPEN_ACCOUNTS, true); }
        catch (EconomyException e) { PermissionManager.authorize(c, a, bank, Permission.MANAGE_FINANCES, true); }
        return bank;
    }

    public CompletableFuture<Boolean> canBuy(Actor a) {
        return db.read(c -> { try { requireBanker(c, a); return true; } catch (EconomyException e) { return false; } });
    }

    /** Rachat de « coins » pieces deja retirees de l'inventaire du banquier. @return montant verse a la banque */
    public CompletableFuture<Long> buyback(Actor banker, int coins, UUID txUuid) {
        return db.write(c -> {
            long bank = requireBanker(c, banker);
            if (coins <= 0 || coins > MAX_PER_BUYBACK) throw new EconomyException("BAD_AMOUNT", "Nombre de pièces invalide.");
            long amount = coins * VALUE;
            TxResult r = TransactionManager.apply(c, new TxRequest(txUuid, TxType.ADJUSTMENT, amount, AccountRef.cash(), AccountRef.business(bank),
                    "Rachat de " + coins + " pièce" + (coins > 1 ? "s" : "") + " académique" + (coins > 1 ? "s" : ""), banker.id()));
            if (r.replayed()) return 0L;
            long now = System.currentTimeMillis();
            Sql.update(c, "INSERT INTO academy_coin_buybacks(bank_id,banker,coins,amount,tx_uuid,created_at) VALUES (?,?,?,?,?,?)",
                    bank, banker.id().toString(), coins, amount, txUuid.toString(), now);
            Records.audit(c, banker.id(), "ACADEMY_COIN_BUYBACK", "COMPANY", bank, "pieces=" + coins + " montant=" + amount, now);
            return amount;
        });
    }
}
