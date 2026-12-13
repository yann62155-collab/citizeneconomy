package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Banque : comptes Premium (sans plafond), Livret A (plafonne, rendement verse chaque jour par le tresor royal,
 * prelevement conserve par la banque) et reglages des taux par le patron de la banque.
 * Le Livret A est hors grand livre « joueurs » : verser = ADJUSTMENT compte -> especes, retirer = l'inverse ;
 * son solde est verifie contre ses propres ecritures (verify()).
 */
public final class SavingsManager {
    public static final long BASIC_LIMIT = 2_000L;
    public static final long SAVINGS_MAX = 20_000L;
    public static final int DEFAULT_RATE_BP = 10;       // 0,10 % par jour
    public static final int DEFAULT_FEE_BP = 2_000;     // 20 % du rendement
    public static final long DEFAULT_PREMIUM_PRICE = 200L;
    public static final int DEFAULT_MAX_RATE_BP = 100;  // plafond du taux : 1 % par jour (modifiable par un admin)
    public static final long MAX_PREMIUM_PRICE = 100_000L;
    static final String RATE = "bank.savings_rate_bp", FEE = "bank.savings_fee_bp", PRICE = "bank.premium_price",
            MAX_RATE = "bank.max_rate_bp", LAST_DAY = "bank.savings_last_day";

    public record Rates(int rateBp, int feeBp, long premiumPrice, int maxRateBp) { }
    public record Livret(long balance, Rates rates) { }
    public record Entry(String kind, long delta, long balanceAfter, String note, long at) { }
    public record Client(UUID uuid, String name, boolean premium, long livret, boolean hasLivret, long balance) { }

    private final Database db;

    public SavingsManager(Database db) { this.db = db; }

    // ------------------------------------------------------------------ lecture

    static Optional<Long> bankId(Connection c) throws SQLException {
        return Sql.one(c, "SELECT id FROM companies WHERE status = 'ACTIVE' AND emblem = 'BAN' ORDER BY id LIMIT 1", rs -> rs.getLong(1));
    }

    public CompletableFuture<Optional<Long>> bank() { return db.read(SavingsManager::bankId); }

    static Rates rates(Connection c) throws SQLException {
        return new Rates((int) num(c, RATE, DEFAULT_RATE_BP), (int) num(c, FEE, DEFAULT_FEE_BP), num(c, PRICE, DEFAULT_PREMIUM_PRICE),
                (int) num(c, MAX_RATE, DEFAULT_MAX_RATE_BP));
    }

    private static long num(Connection c, String key, long def) throws SQLException {
        try { return Long.parseLong(Settings.get(c, key).orElse(String.valueOf(def))); } catch (NumberFormatException e) { return def; }
    }

    public CompletableFuture<Rates> rates() { return db.read(SavingsManager::rates); }

    public static boolean isPremium(Connection c, UUID p) throws SQLException {
        return Sql.exists(c, "SELECT 1 FROM premium_accounts WHERE player_uuid = ?", p);
    }

    public CompletableFuture<Boolean> premium(UUID p) { return db.read(c -> isPremium(c, p)); }

    /** Livret du joueur, ou empty s'il n'en a pas. */
    public CompletableFuture<Optional<Livret>> livret(UUID p) {
        return db.read(c -> {
            Optional<Long> b = Sql.one(c, "SELECT balance FROM savings_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p.toString());
            return b.isEmpty() ? Optional.<Livret>empty() : Optional.of(new Livret(b.get(), rates(c)));
        });
    }

    public CompletableFuture<List<Entry>> entries(UUID p, int limit) {
        return db.read(c -> Sql.query(c, "SELECT kind, delta, balance_after, note, created_at FROM savings_entries WHERE player_uuid = ? ORDER BY id DESC LIMIT ?",
                rs -> new Entry(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getString(4), rs.getLong(5)), p.toString(), limit));
    }

    /** Joueurs du serveur (hors personnages ranges et comptes techniques), filtres par nom. */
    public CompletableFuture<List<Client>> clients(Actor staff, String query, int limit, int offset) {
        return db.read(c -> {
            requireStaff(c, staff, false);
            String q = query == null ? "" : query.trim().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
            return Sql.query(c, "SELECT p.uuid, p.name, (SELECT 1 FROM premium_accounts WHERE player_uuid = p.uuid), "
                            + "(SELECT balance FROM savings_accounts WHERE player_uuid = p.uuid), COALESCE(a.balance,0) "
                            + "FROM v_players p LEFT JOIN personal_accounts a ON a.player_uuid = p.uuid "
                            + "WHERE p.uuid <> ? AND p.mc_name NOT LIKE '%(personnage rangé)%' AND p.mc_name NOT LIKE '%echange%' "
                            + "AND p.name LIKE ? ESCAPE '\\' ORDER BY p.name COLLATE NOCASE LIMIT ? OFFSET ?",
                    rs -> {
                        long sv = rs.getLong(4);
                        return new Client(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getObject(3) != null, sv, rs.getObject(4) != null, rs.getLong(5));
                    }, Actor.COUNCIL_ID.toString(), "%" + q + "%", limit, offset);
        });
    }

    // ------------------------------------------------------------------ droits

    private static long requireStaff(Connection c, Actor staff, boolean mutating) throws SQLException {
        long bank = bankId(c).orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        PermissionManager.authorize(c, staff, bank, Permission.OPEN_ACCOUNTS, mutating);
        return bank;
    }

    private static long requireBoss(Connection c, Actor a) throws SQLException {
        long bank = bankId(c).orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        PermissionManager.Authority au = PermissionManager.authorize(c, a, bank, null, true);
        boolean owner = au.member() != null && au.member().role() == CompanyRole.OWNER;
        if (!owner && !a.admin()) throw new EconomyException("FORBIDDEN", "Réservé au patron de la banque.");
        return bank;
    }

    // ------------------------------------------------------------------ reglages

    public CompletableFuture<Rates> setRates(Actor a, int rateBp, int feeBp, long price) {
        return db.write(c -> {
            requireBoss(c, a);
            Rates cur = rates(c);
            if (rateBp < 0 || rateBp > cur.maxRateBp())
                throw new EconomyException("BAD_RATE", "Taux d'épargne invalide (0 à " + pct(cur.maxRateBp()) + " % par jour).");
            if (feeBp < 0 || feeBp > 10_000) throw new EconomyException("BAD_RATE", "Taux de prélèvement invalide (0 à 100 %).");
            if (price < 0 || price > MAX_PREMIUM_PRICE) throw new EconomyException("BAD_AMOUNT", "Prix du compte Premium invalide (0 à " + fr.citizen.economy.service.Monnaie.ecus(MAX_PREMIUM_PRICE) + ").");
            long now = System.currentTimeMillis();
            String by = a.id().toString();
            Settings.set(c, RATE, String.valueOf(rateBp), by, now);
            Settings.set(c, FEE, String.valueOf(feeBp), by, now);
            Settings.set(c, PRICE, String.valueOf(price), by, now);
            Records.audit(c, a.id(), "BANK_RATES", "BANK", null, "taux=" + rateBp + "bp prélèvement=" + feeBp + "bp premium=" + price, now);
            return rates(c);
        });
    }

    /** Administrateur : plafond du taux journalier (protege le tresor royal). */
    public CompletableFuture<Rates> setMaxRate(Actor admin, int maxBp) {
        return db.write(c -> {
            PermissionManager.requireAdmin(admin);
            if (maxBp < 0 || maxBp > 10_000) throw new EconomyException("BAD_RATE", "Plafond invalide (0 à 100 %).");
            long now = System.currentTimeMillis();
            Settings.set(c, MAX_RATE, String.valueOf(maxBp), admin.id().toString(), now);
            Settings.set(c, RATE, String.valueOf(Math.min(rates(c).rateBp(), maxBp)), admin.id().toString(), now);
            Records.audit(c, admin.id(), "BANK_MAX_RATE", "BANK", null, "plafond=" + maxBp + "bp", now);
            return rates(c);
        });
    }

    static String pct(int bp) { return bp % 100 == 0 ? String.valueOf(bp / 100) : String.format(java.util.Locale.FRANCE, "%.2f", bp / 100.0); }

    // ------------------------------------------------------------------ ouverture

    public CompletableFuture<Boolean> openLivret(Actor staff, UUID player) {
        return db.write(c -> {
            requireStaff(c, staff, true);
            requirePlayer(c, player);
            long now = System.currentTimeMillis();
            if (Sql.exists(c, "SELECT 1 FROM savings_accounts WHERE player_uuid = ?", player.toString()))
                throw new EconomyException("ALREADY", "Ce joueur a déjà un Livret A.");
            Sql.update(c, "INSERT INTO savings_accounts(player_uuid,balance,opened_by,opened_at) VALUES (?,0,?,?)", player.toString(), staff.id().toString(), now);
            Rates r = rates(c);
            Records.audit(c, staff.id(), "SAVINGS_OPEN", "PLAYER", player, "", now);
            Records.notify(c, player, "SAVINGS", "Votre banque vous a ouvert un Livret A (plafond " + fr.citizen.economy.service.Monnaie.ecus(SAVINGS_MAX) + ", " + pct(r.rateBp())
                    + " % par jour, " + pct(r.feeBp()) + " % de prélèvement sur le rendement).", now);
            return true;
        });
    }

    /** Ouvre un compte Premium ; le prix fixe par le patron est preleve sur le compte du joueur au profit de la banque. */
    public CompletableFuture<Boolean> openPremium(Actor staff, UUID player, UUID txUuid) {
        return db.write(c -> {
            long bank = requireStaff(c, staff, true);
            requirePlayer(c, player);
            if (isPremium(c, player)) throw new EconomyException("ALREADY", "Ce joueur a déjà un compte Premium.");
            long now = System.currentTimeMillis();
            long price = rates(c).premiumPrice();
            if (price > 0)
                TransactionManager.apply(c, new TxRequest(txUuid, TxType.INVOICE_PAYMENT, price, AccountRef.personal(player), AccountRef.business(bank),
                        "Compte Premium", staff.id()));
            Sql.update(c, "INSERT INTO premium_accounts(player_uuid,since,granted_by,price) VALUES (?,?,?,?)", player.toString(), now, staff.id().toString(), price);
            Records.audit(c, staff.id(), "PREMIUM_OPEN", "PLAYER", player, "prix=" + price, now);
            Records.notify(c, player, "PREMIUM", "Votre compte Premium est ouvert : plus aucune limite d'argent" + (price > 0 ? " (" + fr.citizen.economy.service.Monnaie.ecus(price) + " prélevés)." : "."), now);
            return true;
        });
    }

    private static void requirePlayer(Connection c, UUID p) throws SQLException {
        if (!Sql.exists(c, "SELECT 1 FROM players WHERE uuid = ?", p.toString())) throw new EconomyException("TARGET_UNKNOWN", "Joueur inconnu.");
    }

    // ------------------------------------------------------------------ livret : versements

    public CompletableFuture<Long> deposit(Actor a, UUID txUuid, long amount) {
        return db.write(c -> {
            long bal = livretBalance(c, a.id());
            if (amount <= 0 || amount > SAVINGS_MAX) throw new EconomyException("BAD_AMOUNT", "Montant invalide.");
            if (bal + amount > SAVINGS_MAX)
                throw new EconomyException("SAVINGS_FULL", "Plafond du Livret A atteint (" + fr.citizen.economy.service.Monnaie.ecus(SAVINGS_MAX) + ") : vous pouvez encore verser " + fr.citizen.economy.service.Monnaie.ecus((SAVINGS_MAX - bal)) + ".");
            TxResult r = TransactionManager.apply(c, new TxRequest(txUuid, TxType.ADJUSTMENT, amount, AccountRef.personal(a.id()), AccountRef.cash(),
                    "Versement sur le Livret A", a.id()));
            if (r.replayed()) return bal;
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE savings_accounts SET balance = balance + ? WHERE player_uuid = ?", amount, a.id().toString());
            entry(c, a.id(), "DEPOSIT", amount, bal + amount, "Versement", now);
            return bal + amount;
        });
    }

    public CompletableFuture<Long> withdraw(Actor a, UUID txUuid, long amount) {
        return db.write(c -> {
            long bal = livretBalance(c, a.id());
            if (amount <= 0) throw new EconomyException("BAD_AMOUNT", "Montant invalide.");
            if (amount > bal) throw new EconomyException("INSUFFICIENT_FUNDS", "Solde du Livret A insuffisant.");
            TxResult r = TransactionManager.apply(c, new TxRequest(txUuid, TxType.ADJUSTMENT, amount, AccountRef.cash(), AccountRef.personal(a.id()),
                    "Retrait du Livret A", a.id()));
            if (r.replayed()) return bal;
            Sql.update(c, "UPDATE savings_accounts SET balance = balance - ? WHERE player_uuid = ?", amount, a.id().toString());
            entry(c, a.id(), "WITHDRAW", -amount, bal - amount, "Retrait", System.currentTimeMillis());
            return bal - amount;
        });
    }

    private static long livretBalance(Connection c, UUID p) throws SQLException {
        return Sql.one(c, "SELECT balance FROM savings_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p.toString())
                .orElseThrow(() -> new EconomyException("NO_LIVRET", "Vous n'avez pas de Livret A : demandez-le à votre banque."));
    }

    private static void entry(Connection c, UUID p, String kind, long delta, long after, String note, long now) throws SQLException {
        Sql.update(c, "INSERT INTO savings_entries(player_uuid,kind,delta,balance_after,note,created_at) VALUES (?,?,?,?,?,?)",
                p.toString(), kind, delta, after, note, now);
    }

    // ------------------------------------------------------------------ interets quotidiens

    /** Verse les interets des jours ecoules (au plus 7 jours de rattrapage). Retourne le nombre de versements. */
    public CompletableFuture<Integer> accrue(long nowMillis) {
        return db.write(c -> {
            ZoneId z = ZoneId.of(Settings.get(c, Settings.TAX_ZONE).orElse(ZoneId.systemDefault().getId()));
            long today = LocalDate.ofInstant(Instant.ofEpochMilli(nowMillis), z).toEpochDay();
            Optional<String> lastS = Settings.get(c, LAST_DAY);
            if (lastS.isEmpty()) { Settings.set(c, LAST_DAY, String.valueOf(today), "system", nowMillis); return 0; }
            long last = Long.parseLong(lastS.get());
            if (today <= last) return 0;
            long first = Math.max(last + 1, today - 6);
            Rates r = rates(c);
            Optional<Long> bank = bankId(c);
            int paid = 0;
            for (long day = first; day <= today; day++) {
                if (r.rateBp() > 0) paid += accrueDay(c, day, r, bank, nowMillis);
            }
            Settings.set(c, LAST_DAY, String.valueOf(today), "system", nowMillis);
            return paid;
        });
    }

    private static int accrueDay(Connection c, long day, Rates r, Optional<Long> bank, long now) throws SQLException {
        record Saver(String uuid, long balance) { }
        List<Saver> savers = Sql.query(c, "SELECT player_uuid, balance FROM savings_accounts WHERE balance > 0 ORDER BY player_uuid",
                rs -> new Saver(rs.getString(1), rs.getLong(2)));
        int paid = 0;
        for (Saver s : savers) {
            long gross = s.balance() * r.rateBp() / 10_000L;
            if (gross <= 0) continue;
            long fee = bank.isPresent() ? gross * r.feeBp() / 10_000L : 0;
            long net = gross - (gross * r.feeBp() / 10_000L);
            net = Math.min(net, SAVINGS_MAX - s.balance());
            long total = net + fee;
            if (total <= 0) continue;
            if (Sql.scalar(c, "SELECT balance FROM treasury WHERE id = 1") < total) continue; // tresor insuffisant : pas de rendement ce jour-la
            UUID player = UUID.fromString(s.uuid());
            if (net > 0)
                TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("savings:net:" + s.uuid() + ":" + day).getBytes()), TxType.ROYAL_EXPENSE,
                        net, AccountRef.treasury(), AccountRef.cash(), "Rendement du Livret A", null));
            if (fee > 0)
                TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("savings:fee:" + s.uuid() + ":" + day).getBytes()), TxType.ROYAL_EXPENSE,
                        fee, AccountRef.treasury(), AccountRef.business(bank.get()), "Prélèvement sur le Livret A", null));
            if (net > 0) {
                Sql.update(c, "UPDATE savings_accounts SET balance = balance + ? WHERE player_uuid = ?", net, s.uuid());
                entry(c, player, "INTEREST", net, s.balance() + net, "Rendement du jour (prélèvement " + fr.citizen.economy.service.Monnaie.ecus((gross - net)) + ")", now);
                Records.notify(c, player, "SAVINGS", "Livret A : +" + fr.citizen.economy.service.Monnaie.ecus(net) + " de rendement (prélèvement de la banque : " + fr.citizen.economy.service.Monnaie.ecus((gross - net)) + ").", now);
                paid++;
            }
        }
        return paid;
    }

    // ------------------------------------------------------------------ controle

    /** Anomalies : solde d'un livret different de la somme de ses ecritures, ou livret au-dessus du plafond. */
    public CompletableFuture<List<String>> verify() {
        return db.read(c -> new ArrayList<>(Sql.query(c,
                "SELECT s.player_uuid || ' livret=' || s.balance || ' ecritures=' || COALESCE((SELECT SUM(delta) FROM savings_entries WHERE player_uuid = s.player_uuid),0) "
                        + "FROM savings_accounts s WHERE s.balance <> COALESCE((SELECT SUM(delta) FROM savings_entries WHERE player_uuid = s.player_uuid),0) OR s.balance > " + SAVINGS_MAX,
                rs -> rs.getString(1))));
    }
}
