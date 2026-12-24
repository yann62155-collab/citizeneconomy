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
 * Prets de la banque (entreprise d'embleme BAN) aux joueurs.
 * <ol>
 *   <li>La banque evalue le risque du joueur (comportement financier), choisit le montant, la duree et le taux, puis fait une offre.</li>
 *   <li>Le joueur accepte : le montant passe du compte de la banque au sien.</li>
 *   <li>Chaque jour, l'echeance est prelevee sur son compte au profit de la banque (ce qui manque est reporte).</li>
 *   <li>S'il n'est plus whitelist, le reste du est repris sur son compte puis son Livret A ; ce qui manque est une perte de la banque.</li>
 * </ol>
 */
public final class LoanManager {
    public static final long MAX_PRINCIPAL = 1_000_000L;
    public static final int MAX_DAYS = 90;
    public static final int MAX_RATE_BP = 10_000;
    public static final long OFFER_TTL = 3L * 24 * 3600 * 1000; // offre valable 3 jours
    static final String LAST_DAY = "loans.last_day";

    public record Loan(long id, long bankId, UUID player, String playerName, long principal, int rateBp, int days, long totalDue,
                       long dailyAmount, long repaid, String status, int riskScore, int missedDays, long createdAt, long acceptedAt,
                       long closedAt, long loss) {
        public long remaining() { return Math.max(0, totalDue - repaid); }
    }

    public record Entry(String kind, long amount, String note, long at) { }

    public record Factor(String label, int points) { }

    /** score 0 (sur) a 100 (tres risque), categorie, taux conseille, details. */
    public record Risk(int score, String level, int suggestedRateBp, long daily, List<Factor> factors, long wealth, long income30) { }

    /** Emprunteur d'un pret en cours, pour la verification de la whitelist. */
    public record Borrower(long loanId, UUID player, String mcName, long unlistedSince) { }

    private final Database db;

    public LoanManager(Database db) { this.db = db; }

    // ------------------------------------------------------------------ outils

    static long totalDue(long principal, int rateBp) { return principal + (principal * rateBp + 9_999) / 10_000; }

    static long daily(long total, int days) { return (total + days - 1) / days; }

    private static long today(Connection c, long now) throws SQLException {
        ZoneId z = ZoneId.of(Settings.get(c, Settings.TAX_ZONE).orElse(ZoneId.systemDefault().getId()));
        return LocalDate.ofInstant(Instant.ofEpochMilli(now), z).toEpochDay();
    }

    private static long bankOf(Connection c) throws SQLException {
        return SavingsManager.bankId(c).orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
    }

    /** Lire les prets : droit « Ouvrir les comptes » ou « Gérer les finances » de la banque. */
    private static long requireBankReader(Connection c, Actor a) throws SQLException {
        long bank = bankOf(c);
        try { PermissionManager.authorize(c, a, bank, Permission.OPEN_ACCOUNTS, false); }
        catch (EconomyException e) { PermissionManager.authorize(c, a, bank, Permission.MANAGE_FINANCES, false); }
        return bank;
    }

    /** Preter (argent de l'entreprise) : droit « Gérer les finances » de la banque (patron, gerant). */
    private static long requireLender(Connection c, Actor a) throws SQLException {
        long bank = bankOf(c);
        PermissionManager.authorize(c, a, bank, Permission.MANAGE_FINANCES, true);
        return bank;
    }

    private static final String SELECT = "SELECT l.id, l.bank_id, l.player_uuid, COALESCE(p.name,'?'), l.principal, l.rate_bp, l.days, l.total_due, "
            + "l.daily_amount, l.repaid, l.status, l.risk_score, l.missed_days, l.created_at, COALESCE(l.accepted_at,0), COALESCE(l.closed_at,0), l.loss "
            + "FROM loans l LEFT JOIN v_players p ON p.uuid = l.player_uuid ";

    private static Loan map(java.sql.ResultSet rs) throws SQLException {
        return new Loan(rs.getLong(1), rs.getLong(2), UUID.fromString(rs.getString(3)), rs.getString(4), rs.getLong(5), rs.getInt(6), rs.getInt(7),
                rs.getLong(8), rs.getLong(9), rs.getLong(10), rs.getString(11), rs.getInt(12), rs.getInt(13), rs.getLong(14), rs.getLong(15),
                rs.getLong(16), rs.getLong(17));
    }

    private static Loan loan(Connection c, long id) throws SQLException {
        return Sql.one(c, SELECT + "WHERE l.id = ?", LoanManager::map, id).orElseThrow(() -> new EconomyException("NOT_FOUND", "Prêt introuvable."));
    }

    private static void entry(Connection c, long loan, String kind, long amount, String note, long now) throws SQLException {
        Sql.update(c, "INSERT INTO loan_entries(loan_id,kind,amount,note,created_at) VALUES (?,?,?,?,?)", loan, kind, amount, note, now);
    }

    private static void notifyBank(Connection c, long bank, String msg, long now) throws SQLException {
        Optional<String> owner = Sql.one(c, "SELECT owner_uuid FROM companies WHERE id = ?", rs -> rs.getString(1), bank);
        if (owner.isPresent() && owner.get() != null) Records.notify(c, UUID.fromString(owner.get()), "LOAN", msg, now);
    }

    private static String ecus(long n) { return Monnaie.ecus(n); }

    // ------------------------------------------------------------------ risque

    /** Evalue le risque de preter « principal » sur « days » jours au joueur. */
    public CompletableFuture<Risk> risk(Actor a, UUID player, long principal, int days) {
        return db.read(c -> {
            requireBankReader(c, a);
            return risk(c, player, principal, days, System.currentTimeMillis());
        });
    }

    static Risk risk(Connection c, UUID player, long principal, int days, long now) throws SQLException {
        String p = player.toString();
        if (!Sql.exists(c, "SELECT 1 FROM players WHERE uuid = ?", p)) throw new EconomyException("TARGET_UNKNOWN", "Joueur inconnu.");
        List<Factor> f = new ArrayList<>();
        int score = 40;

        long balance = Sql.one(c, "SELECT balance FROM personal_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p).orElse(0L);
        long livret = Sql.one(c, "SELECT balance FROM savings_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p).orElse(0L);
        long wealth = balance + livret;
        long dailyAmt = daily(totalDue(principal, 0), Math.max(1, days));
        if (wealth >= principal) f.add(new Factor("Épargne supérieure au montant demandé (" + ecus(wealth) + ")", -15));
        else if (wealth * 2 >= principal) f.add(new Factor("Épargne égale à au moins la moitié du prêt (" + ecus(wealth) + ")", -8));
        else if (wealth * 10 < principal) f.add(new Factor("Presque aucune épargne (" + ecus(wealth) + ")", 10));

        long since30 = now - 30L * 24 * 3600 * 1000;
        long income = Sql.scalar(c, "SELECT COALESCE(SUM(e.delta),0) FROM ledger_entries e JOIN transactions t ON t.id = e.tx_id "
                + "WHERE e.account_type = 'PERSONAL' AND e.account_id = ? AND e.delta > 0 AND e.created_at >= ? AND t.description NOT LIKE 'Prêt n°%'", p, since30);
        long perDay = income / 30;
        if (perDay >= dailyAmt * 2) f.add(new Factor("Revenus réguliers : ~" + ecus(perDay) + " par jour sur 30 jours", -15));
        else if (perDay >= dailyAmt) f.add(new Factor("Revenus suffisants pour l'échéance (~" + ecus(perDay) + " par jour)", -5));
        else if (perDay * 2 < dailyAmt) f.add(new Factor("Revenus faibles face à l'échéance (~" + ecus(perDay) + " par jour)", 15));

        long firstSeen = Sql.one(c, "SELECT first_seen FROM players WHERE uuid = ?", rs -> rs.getLong(1), p).orElse(now);
        long ageDays = (now - firstSeen) / (24L * 3600 * 1000);
        if (ageDays < 3) f.add(new Factor("Arrivé sur le serveur il y a moins de 3 jours", 15));
        else if (ageDays < 14) f.add(new Factor("Arrivé il y a " + ageDays + " jours", 5));
        else if (ageDays >= 30) f.add(new Factor("Citoyen depuis " + ageDays + " jours", -5));

        long overdue = Sql.scalar(c, "SELECT COUNT(*) FROM invoices WHERE recipient_type = 'PLAYER' AND recipient_id = ? AND status = 'OVERDUE'", p);
        if (overdue > 0) f.add(new Factor(overdue + " facture(s) impayée(s) en retard", (int) Math.min(30, overdue * 10)));
        long refused = Sql.scalar(c, "SELECT COUNT(*) FROM invoices WHERE recipient_type = 'PLAYER' AND recipient_id = ? AND status = 'REFUSED' AND issued_at >= ?", p, since30);
        if (refused > 0) f.add(new Factor(refused + " facture(s) refusée(s) ce mois-ci", (int) Math.min(9, refused * 3)));
        long paidInv = Sql.scalar(c, "SELECT COUNT(*) FROM invoices WHERE recipient_type = 'PLAYER' AND recipient_id = ? AND status = 'PAID'", p);
        if (paidInv >= 3) f.add(new Factor(paidInv + " factures payées", -5));

        long repaidLoans = Sql.scalar(c, "SELECT COUNT(*) FROM loans WHERE player_uuid = ? AND status = 'REPAID'", p);
        if (repaidLoans > 0) f.add(new Factor(repaidLoans + " prêt(s) déjà remboursé(s)", (int) -Math.min(15, repaidLoans * 5)));
        long recovered = Sql.scalar(c, "SELECT COUNT(*) FROM loans WHERE player_uuid = ? AND status = 'RECOVERED'", p);
        if (recovered > 0) f.add(new Factor(recovered + " prêt(s) repris par la banque (départ du serveur)", (int) Math.min(50, recovered * 25)));
        long missed = Sql.scalar(c, "SELECT COALESCE(SUM(missed_days),0) FROM loans WHERE player_uuid = ? AND status IN ('ACTIVE','REPAID','RECOVERED')", p);
        if (missed > 0) f.add(new Factor(missed + " échéance(s) manquée(s) par le passé", (int) Math.min(20, missed * 2)));
        long active = Sql.scalar(c, "SELECT COUNT(*) FROM loans WHERE player_uuid = ? AND status = 'ACTIVE'", p);
        long owed = Sql.scalar(c, "SELECT COALESCE(SUM(total_due - repaid),0) FROM loans WHERE player_uuid = ? AND status = 'ACTIVE'", p);
        if (active > 0) f.add(new Factor(active + " prêt(s) en cours, " + ecus(owed) + " encore dus", (int) Math.min(30, active * 10)));

        if (SavingsManager.isPremium(c, player)) f.add(new Factor("Compte Premium", -5));

        for (Factor x : f) score += x.points();
        score = Math.max(0, Math.min(100, score));
        String level = score < 25 ? "faible" : score < 50 ? "modéré" : score < 75 ? "élevé" : "très élevé";
        int suggested = 500 + score * 30; // 5 % a 35 % sur la duree du pret
        return new Risk(score, level, suggested, dailyAmt, f, wealth, income);
    }

    // ------------------------------------------------------------------ banque : offre

    /** La banque propose un pret ; le joueur doit l'accepter. @return l'identifiant du pret */
    public CompletableFuture<Long> offer(Actor a, UUID player, long principal, int days, int rateBp) {
        return db.write(c -> {
            long bank = requireLender(c, a);
            if (principal <= 0 || principal > MAX_PRINCIPAL) throw new EconomyException("BAD_AMOUNT", "Montant invalide (1 à " + ecus(MAX_PRINCIPAL) + ").");
            if (days < 1 || days > MAX_DAYS) throw new EconomyException("BAD_DAYS", "Durée invalide (1 à " + MAX_DAYS + " jours).");
            if (rateBp < 0 || rateBp > MAX_RATE_BP) throw new EconomyException("BAD_RATE", "Taux invalide (0 à 100 % sur la durée du prêt).");
            if (Sql.exists(c, "SELECT 1 FROM employees WHERE company_id = ? AND player_uuid = ?", bank, player.toString())
                    || Sql.exists(c, "SELECT 1 FROM companies WHERE id = ? AND owner_uuid = ?", bank, player.toString()))
                throw new EconomyException("FORBIDDEN", "La banque ne prête pas à ses propres membres.");
            if (Sql.exists(c, "SELECT 1 FROM loans WHERE player_uuid = ? AND status = 'OFFER'", player.toString()))
                throw new EconomyException("ALREADY", "Ce joueur a déjà une offre de prêt en attente.");
            long cash = Sql.one(c, "SELECT balance FROM business_accounts WHERE company_id = ?", rs -> rs.getLong(1), bank).orElse(0L);
            if (cash < principal) throw new EconomyException("INSUFFICIENT_FUNDS", "Le compte de la banque n'a que " + ecus(cash) + " : impossible de prêter " + ecus(principal) + ".");
            long now = System.currentTimeMillis();
            Risk r = risk(c, player, principal, days, now);
            long total = totalDue(principal, rateBp);
            long id = Sql.insert(c, "INSERT INTO loans(bank_id,player_uuid,principal,rate_bp,days,total_due,daily_amount,status,risk_score,created_by,created_at) "
                    + "VALUES (?,?,?,?,?,?,?,'OFFER',?,?,?)", bank, player.toString(), principal, rateBp, days, total, daily(total, days), r.score(), a.id().toString(), now);
            Records.audit(c, a.id(), "LOAN_OFFER", "PLAYER", player, "pret=" + id + " montant=" + principal + " jours=" + days + " taux=" + rateBp + "bp risque=" + r.score(), now);
            Records.notify(c, player, "LOAN", "La banque vous propose un prêt de " + ecus(principal) + " : " + ecus(total) + " à rembourser en " + days
                    + " jours (" + ecus(daily(total, days)) + " prélevés chaque jour). Acceptez ou refusez dans /ceconomy → Ma banque (offre valable 3 jours).", now);
            return id;
        });
    }

    public CompletableFuture<Boolean> cancel(Actor a, long loanId) {
        return db.write(c -> {
            long bank = requireLender(c, a);
            Loan l = loan(c, loanId);
            if (l.bankId() != bank || !"OFFER".equals(l.status())) throw new EconomyException("BAD_STATE", "Seule une offre en attente peut être annulée.");
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE loans SET status = 'CANCELLED', closed_at = ? WHERE id = ?", now, loanId);
            Records.notify(c, l.player(), "LOAN", "La banque a retiré son offre de prêt de " + ecus(l.principal()) + ".", now);
            return true;
        });
    }

    // ------------------------------------------------------------------ joueur

    public CompletableFuture<List<Loan>> mine(UUID player) {
        return db.read(c -> Sql.query(c, SELECT + "WHERE l.player_uuid = ? AND l.status IN ('OFFER','ACTIVE') ORDER BY l.id", LoanManager::map, player.toString()));
    }

    /** Le joueur accepte l'offre : le montant est vire du compte de la banque vers le sien. */
    public CompletableFuture<Loan> accept(Actor a, long loanId) {
        return db.write(c -> {
            Loan l = loan(c, loanId);
            if (!l.player().equals(a.id())) throw new EconomyException("FORBIDDEN", "Cette offre ne vous est pas destinée.");
            if (!"OFFER".equals(l.status())) throw new EconomyException("BAD_STATE", "Cette offre n'est plus valable.");
            long now = System.currentTimeMillis();
            if (now - l.createdAt() > OFFER_TTL) {
                Sql.update(c, "UPDATE loans SET status = 'CANCELLED', closed_at = ? WHERE id = ?", now, loanId);
                throw new EconomyException("EXPIRED", "Cette offre a expiré (3 jours).");
            }
            TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("loan:disburse:" + loanId).getBytes()), TxType.TRANSFER, l.principal(),
                    AccountRef.business(l.bankId()), AccountRef.personal(l.player()), "Prêt n°" + loanId + " de la banque", a.id()));
            Sql.update(c, "UPDATE loans SET status = 'ACTIVE', accepted_at = ?, last_day = ? WHERE id = ?", now, today(c, now), loanId);
            entry(c, loanId, "DISBURSE", l.principal(), "Prêt versé", now);
            Records.audit(c, a.id(), "LOAN_ACCEPT", "LOAN", loanId, "montant=" + l.principal(), now);
            notifyBank(c, l.bankId(), l.playerName() + " a accepté le prêt n°" + loanId + " de " + ecus(l.principal()) + ".", now);
            return loan(c, loanId);
        });
    }

    public CompletableFuture<Boolean> refuse(Actor a, long loanId) {
        return db.write(c -> {
            Loan l = loan(c, loanId);
            if (!l.player().equals(a.id())) throw new EconomyException("FORBIDDEN", "Cette offre ne vous est pas destinée.");
            if (!"OFFER".equals(l.status())) throw new EconomyException("BAD_STATE", "Cette offre n'est plus valable.");
            long now = System.currentTimeMillis();
            Sql.update(c, "UPDATE loans SET status = 'REFUSED', closed_at = ? WHERE id = ?", now, loanId);
            notifyBank(c, l.bankId(), l.playerName() + " a refusé l'offre de prêt n°" + loanId + ".", now);
            return true;
        });
    }

    /** Remboursement anticipe : tout le reste du d'un coup (ou ce que le compte permet). @return montant paye */
    public CompletableFuture<Long> repayNow(Actor a, long loanId, UUID txUuid) {
        return db.write(c -> {
            Loan l = loan(c, loanId);
            if (!l.player().equals(a.id())) throw new EconomyException("FORBIDDEN", "Ce prêt n'est pas le vôtre.");
            if (!"ACTIVE".equals(l.status())) throw new EconomyException("BAD_STATE", "Ce prêt n'est pas en cours.");
            long bal = Sql.one(c, "SELECT balance FROM personal_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), l.player().toString()).orElse(0L);
            long pay = Math.min(bal, l.remaining());
            if (pay <= 0) throw new EconomyException("INSUFFICIENT_FUNDS", "Votre compte est vide.");
            TxResult r = TransactionManager.apply(c, new TxRequest(txUuid, TxType.TRANSFER, pay, AccountRef.personal(l.player()), AccountRef.business(l.bankId()),
                    "Prêt n°" + loanId + " : remboursement anticipé", a.id()));
            if (r.replayed()) return 0L;
            long now = System.currentTimeMillis();
            paid(c, l, pay, "EARLY", "Remboursement anticipé", now);
            return pay;
        });
    }

    private static void paid(Connection c, Loan l, long amount, String kind, String note, long now) throws SQLException {
        Sql.update(c, "UPDATE loans SET repaid = repaid + ? WHERE id = ?", amount, l.id());
        entry(c, l.id(), kind, amount, note, now);
        if (l.repaid() + amount >= l.totalDue()) {
            Sql.update(c, "UPDATE loans SET status = 'REPAID', closed_at = ? WHERE id = ?", now, l.id());
            Records.notify(c, l.player(), "LOAN", "Prêt n°" + l.id() + " entièrement remboursé. Merci !", now);
            notifyBank(c, l.bankId(), l.playerName() + " a fini de rembourser le prêt n°" + l.id() + " (" + ecus(l.totalDue()) + ").", now);
        }
    }

    // ------------------------------------------------------------------ banque : suivi

    public CompletableFuture<List<Loan>> ofBank(Actor a, boolean closed) {
        return db.read(c -> {
            long bank = requireBankReader(c, a);
            return Sql.query(c, SELECT + "WHERE l.bank_id = ? AND l.status " + (closed ? "NOT IN ('OFFER','ACTIVE')" : "IN ('OFFER','ACTIVE')")
                    + " ORDER BY l.id DESC LIMIT 60", LoanManager::map, bank);
        });
    }

    public CompletableFuture<Loan> get(Actor a, long loanId) {
        return db.read(c -> {
            Loan l = loan(c, loanId);
            if (!l.player().equals(a.id())) {
                long bank = requireBankReader(c, a);
                if (l.bankId() != bank) throw new EconomyException("FORBIDDEN", "Prêt d'une autre banque.");
            }
            return l;
        });
    }

    public CompletableFuture<List<Entry>> entries(Actor a, long loanId) {
        return get(a, loanId).thenCompose(l -> db.read(c -> Sql.query(c, "SELECT kind, amount, note, created_at FROM loan_entries WHERE loan_id = ? ORDER BY id DESC LIMIT 40",
                rs -> new Entry(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getLong(4)), loanId)));
    }

    // ------------------------------------------------------------------ prelevements quotidiens

    /** Preleve les echeances des jours ecoules (au plus 7 jours de rattrapage). @return nombre de prelevements */
    public CompletableFuture<Integer> collect(long nowMillis) {
        return db.write(c -> {
            long today = today(c, nowMillis);
            // offres expirees
            Sql.update(c, "UPDATE loans SET status = 'CANCELLED', closed_at = ? WHERE status = 'OFFER' AND created_at < ?", nowMillis, nowMillis - OFFER_TTL);
            Optional<String> lastS = Settings.get(c, LAST_DAY);
            if (lastS.isEmpty()) { Settings.set(c, LAST_DAY, String.valueOf(today), "system", nowMillis); return 0; }
            long last = Long.parseLong(lastS.get());
            if (today <= last) return 0;
            int n = 0;
            for (long day = Math.max(last + 1, today - 6); day <= today; day++) n += collectDay(c, day, nowMillis);
            Settings.set(c, LAST_DAY, String.valueOf(today), "system", nowMillis);
            return n;
        });
    }

    private static int collectDay(Connection c, long day, long now) throws SQLException {
        List<Loan> active = Sql.query(c, SELECT + "WHERE l.status = 'ACTIVE' AND (l.last_day IS NULL OR l.last_day < ?) ORDER BY l.id", LoanManager::map, day);
        int n = 0;
        for (Loan l : active) {
            long due = Math.min(l.dailyAmount(), l.remaining());
            long bal = Sql.one(c, "SELECT balance FROM personal_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), l.player().toString()).orElse(0L);
            long take = Math.min(due, bal);
            if (take > 0) {
                TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("loan:pay:" + l.id() + ":" + day).getBytes()), TxType.TRANSFER, take,
                        AccountRef.personal(l.player()), AccountRef.business(l.bankId()), "Prêt n°" + l.id() + " : échéance du jour", null));
                paid(c, l, take, "PAYMENT", "Échéance du jour", now);
                n++;
            }
            if (take < due) {
                Sql.update(c, "UPDATE loans SET missed_days = missed_days + 1 WHERE id = ?", l.id());
                entry(c, l.id(), "MISSED", due - take, "Échéance incomplète (compte insuffisant)", now);
                Records.notify(c, l.player(), "LOAN", "Prêt n°" + l.id() + " : échéance de " + ecus(due) + " non couverte (" + ecus(take)
                        + " prélevés). Le reste est reporté : approvisionnez votre compte.", now);
                notifyBank(c, l.bankId(), "Prêt n°" + l.id() + " (" + l.playerName() + ") : échéance incomplète, " + ecus(due - take) + " manquants.", now);
            }
            Sql.update(c, "UPDATE loans SET last_day = ? WHERE id = ? AND status = 'ACTIVE'", day, l.id());
        }
        return n;
    }

    // ------------------------------------------------------------------ whitelist

    public CompletableFuture<List<Borrower>> borrowers() {
        return db.read(c -> Sql.query(c, "SELECT l.id, l.player_uuid, p.name, COALESCE(l.unlisted_since,0) FROM loans l JOIN players p ON p.uuid = l.player_uuid "
                + "WHERE l.status = 'ACTIVE'", rs -> new Borrower(rs.getLong(1), UUID.fromString(rs.getString(2)), rs.getString(3), rs.getLong(4))));
    }

    /** Le joueur est (de nouveau) whitelist : on oublie l'alerte. */
    public CompletableFuture<Void> listed(long loanId) {
        return db.write(c -> { Sql.update(c, "UPDATE loans SET unlisted_since = NULL WHERE id = ?", loanId); return null; });
    }

    /**
     * Le joueur n'est plus whitelist. Premiere constatation : on la note. Encore vrai au moins « confirmMillis » plus tard :
     * le reste du est repris sur son compte puis sur son Livret A. @return le montant repris, ou -1 si on attend confirmation
     */
    public CompletableFuture<Long> unlisted(long loanId, long now, long confirmMillis) {
        return db.write(c -> {
            Loan l = loan(c, loanId);
            if (!"ACTIVE".equals(l.status())) return -1L;
            long since = Sql.one(c, "SELECT COALESCE(unlisted_since,0) FROM loans WHERE id = ?", rs -> rs.getLong(1), loanId).orElse(0L);
            if (since == 0) { Sql.update(c, "UPDATE loans SET unlisted_since = ? WHERE id = ?", now, loanId); return -1L; }
            if (now - since < confirmMillis) return -1L;
            return recover(c, l, now, "n'est plus whitelist");
        });
    }

    static long recover(Connection c, Loan l, long now, String why) throws SQLException {
        long rest = l.remaining();
        long got = 0;
        String p = l.player().toString();
        long bal = Sql.one(c, "SELECT balance FROM personal_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p).orElse(0L);
        long fromAccount = Math.min(bal, rest);
        if (fromAccount > 0) {
            TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("loan:recover:" + l.id()).getBytes()), TxType.TRANSFER, fromAccount,
                    AccountRef.personal(l.player()), AccountRef.business(l.bankId()), "Prêt n°" + l.id() + " : reprise par la banque", null));
            got += fromAccount;
        }
        long livret = Sql.one(c, "SELECT balance FROM savings_accounts WHERE player_uuid = ?", rs -> rs.getLong(1), p).orElse(0L);
        long fromLivret = Math.min(livret, rest - got);
        if (fromLivret > 0) {
            TransactionManager.apply(c, new TxRequest(UUID.nameUUIDFromBytes(("loan:recover-livret:" + l.id()).getBytes()), TxType.ADJUSTMENT, fromLivret,
                    AccountRef.cash(), AccountRef.business(l.bankId()), "Prêt n°" + l.id() + " : reprise sur le Livret A", null));
            Sql.update(c, "UPDATE savings_accounts SET balance = balance - ? WHERE player_uuid = ?", fromLivret, p);
            Sql.update(c, "INSERT INTO savings_entries(player_uuid,kind,delta,balance_after,note,created_at) VALUES (?,'WITHDRAW',?,?,?,?)",
                    p, -fromLivret, livret - fromLivret, "Reprise du prêt n°" + l.id() + " par la banque", now);
            got += fromLivret;
        }
        long loss = rest - got;
        Sql.update(c, "UPDATE loans SET repaid = repaid + ?, loss = ?, status = 'RECOVERED', closed_at = ? WHERE id = ?", got, loss, now, l.id());
        if (got > 0) entry(c, l.id(), "RECOVERY", got, "Reprise automatique : le joueur " + why, now);
        if (loss > 0) entry(c, l.id(), "LOSS", loss, "Non récupérable (compte et Livret A vides)", now);
        Records.audit(c, null, "LOAN_RECOVERED", "LOAN", l.id(), "repris=" + got + " perte=" + loss, now);
        notifyBank(c, l.bankId(), "Prêt n°" + l.id() + " : " + l.playerName() + " " + why + ". " + ecus(got) + " repris par la banque"
                + (loss > 0 ? ", " + ecus(loss) + " perdus." : " : prêt soldé."), now);
        Records.notify(c, l.player(), "LOAN", "Prêt n°" + l.id() + " : vous n'êtes plus whitelist, la banque a repris " + ecus(got) + ".", now);
        return got;
    }
}
