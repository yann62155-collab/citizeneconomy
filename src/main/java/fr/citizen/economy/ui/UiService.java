package fr.citizen.economy.ui;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.service.*;
import fr.citizen.economy.ui.View.Btn;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Coeur de l'interface pilotee par le serveur : construit chaque ecran (View) et execute les actions des boutons.
 * Aucune donnee du client n'est crue : l'identite (Actor) vient du serveur, chaque action repasse par les services
 * metier qui revalident permissions, soldes et montants. Appeler depuis un thread de travail (appels bloquants).
 */
public final class UiService {
    private static final Set<String> KEEP = Set.of("id", "p", "a", "i", "d", "r", "mode", "role", "pr", "s", "per", "rc", "c", "dir", "blk", "art", "idx", "l", "amt", "days", "hid");
    private static final long DAY = 86_400_000L;
    private static final int LIST = 25;

    private final Economy eco;
    private final CashPlatform cash;
    private final LongSupplier clock;
    private final Map<UUID, ArrayDeque<Long>> recent = new ConcurrentHashMap<>();
    private volatile ZoneId zone = ZoneId.systemDefault();
    private volatile long zoneAt = 0;

    private final HibouDirectory hibou;
    private final Broadcaster broadcaster;
    private final ItemCatalog catalog;

    public UiService(Economy eco, CashPlatform cash) { this(eco, cash, System::currentTimeMillis, HibouDirectory.NONE); }
    public UiService(Economy eco, CashPlatform cash, LongSupplier clock) { this(eco, cash, clock, HibouDirectory.NONE); }
    public UiService(Economy eco, CashPlatform cash, LongSupplier clock, HibouDirectory hibou) { this(eco, cash, clock, hibou, Broadcaster.NONE); }
    public UiService(Economy eco, CashPlatform cash, LongSupplier clock, HibouDirectory hibou, Broadcaster broadcaster) {
        this(eco, cash, clock, hibou, broadcaster, ItemCatalog.NONE);
    }
    public UiService(Economy eco, CashPlatform cash, LongSupplier clock, HibouDirectory hibou, Broadcaster broadcaster, ItemCatalog catalog) {
        this.eco = eco; this.cash = cash; this.clock = clock; this.hibou = hibou; this.broadcaster = broadcaster; this.catalog = catalog;
    }

    // ================================================================== point d'entree

    /** Traite une requete du client (open ou action) et renvoie TOUJOURS une vue a afficher. */
    public View handle(Actor a, String action, Map<String, String> args) {
        String target = args.getOrDefault("_v", "main");
        if (action.equals("recipe.delete")) target = "recipes"; // la recette n'existe plus : retour a la liste
        try {
            rateLimit(a);
            if (action.equals("open")) return render(a, args.getOrDefault("to", "main"), args, null, "info");
            String msg = perform(a, action, args);
            String go = args.remove("_go"); // ecran suivant choisi par l'action (ex. article cree : editeur)
            if (go != null) target = go;
            return render(a, action.equals("svc.create") ? "svc_company" : target, args, msg, "ok"); // demande publiee : retour a la liste de l'entreprise
        } catch (Throwable t) {
            Throwable u = EconomyException.unwrap(t);
            String text;
            if (u instanceof EconomyException e) text = e.getMessage();
            else { text = "Erreur interne (voir les journaux du serveur)."; System.err.println("[CitizenEconomy] erreur UI : " + u); u.printStackTrace(); }
            String back = action.equals("open") ? args.getOrDefault("_v", "main") : target;
            try { return render(a, back, args, text, "err"); }
            catch (Throwable t2) { return render(a, "main", Map.of(), text, "err"); }
        }
    }

    /** Ecran d'ou vient l'action, avec un message d'erreur (actions traitees hors de ce service, ex. ouverture du journal). */
    public View errorView(Actor a, Map<String, String> args, String text) {
        String back = args.getOrDefault("_v", "main");
        try { return render(a, back, args, text, "err"); }
        catch (Throwable t) { return render(a, "main", Map.of(), text, "err"); }
    }

    private void rateLimit(Actor a) {
        ArrayDeque<Long> q = recent.computeIfAbsent(a.id(), k -> new ArrayDeque<>());
        long now = clock.getAsLong();
        synchronized (q) {
            while (!q.isEmpty() && now - q.peekFirst() > 1000) q.pollFirst();
            if (q.size() >= 8) throw new EconomyException("RATE", "Trop d'actions : patientez un instant.");
            q.addLast(now);
        }
    }

    private View render(Actor a, String id, Map<String, String> args, String msg, String kind) {
        ViewBuilder b = switch (id) {
            case "main" -> vMain(a, args);
            case "bank" -> vBank(a, args);
            case "bank_clients" -> vBankClients(a, args);
            case "bank_rates" -> vBankRates(a, args);
            case "loans" -> vLoans(a, args);
            case "grades" -> vGrades(a, args);
            case "houses" -> vHouses(a, args);
            case "house_rent" -> vHouseRent(a, args);
            case "loan_new" -> vLoanNew(a, args);
            case "loan" -> vLoan(a, args);
            case "create" -> vCreate(a, args);
            case "companies" -> vCompanies(a, args);
            case "company" -> vCompany(a, args);
            case "employees" -> vEmployees(a, args);
            case "perms" -> vPerms(a, args);
            case "salaryhist" -> vSalaryHist(a, args);
            case "cbank" -> vCompanyBank(a, args);
            case "cboard" -> vCompanyBoard(a, args);
            case "board" -> vBoard(a, args);
            case "invoices" -> vInvoices(a, args);
            case "invoice" -> vInvoice(a, args);
            case "cinvoices" -> vCompanyInvoices(a, args);
            case "tax" -> vTax(a, args);
            case "ctax" -> vCompanyTax(a, args);
            case "notifs" -> vNotifs(a, args);
            case "pos" -> vPos(a, args);
            case "stock" -> vStock(a, args);
            case "stock_item" -> vStockItem(a, args);
            case "recipes" -> vRecipes(a, args);
            case "recipe" -> vRecipe(a, args);
            case "svc_board" -> vServiceBoard(a, args);
            case "svc_company" -> vServiceCompany(a, args);
            case "svc_new" -> vServiceNew(a, args);
            case "sales" -> vSales(a, args);
            case "buyback" -> vBuyback(a, args);
            case "sale" -> vSale(a, args);
            case "acct" -> vAcct(a, args);
            case "acct_journal" -> vAcctJournal(a, args);
            case "acct_manual" -> vAcctManual(a, args);
            case "academy" -> vAcademies(a, args);
            case "jou" -> vJournal(a, args);
            case "jou_art" -> vJournalArticle(a, args);
            case "jou_edit" -> vJournalEdit(a, args);
            case "jou_block" -> vJournalBlock(a, args);
            case "acad" -> vAcademy(a, args);
            case "acad_log" -> vAcademyLog(a, args);
            case "census" -> vCensus(a, args);
            case "adm_census" -> vAdmCensus(a, args);
            case "adm_census_p" -> vAdmCensusPlayer(a, args);
            case "admin", "treasury", "adm_staff", "adm_companies", "adm_requests", "adm_reqinfo", "adm_players", "adm_members", "adm_tax", "adm_tx",
                 "adm_taxhist", "adm_ann", "adm_audit", "adm_settings", "adm_limits" -> vAdmin(a, id, args);
            default -> throw new EconomyException("BAD_VIEW", "Écran inconnu.");
        };
        return b.message(msg, kind).build();
    }

    // ================================================================== utilitaires

    private ViewBuilder vb(String id, String title, Map<String, String> args) {
        Map<String, String> p = new LinkedHashMap<>();
        for (String k : KEEP) if (args.containsKey(k)) p.put(k, args.get(k));
        return new ViewBuilder(id, title, p);
    }

    private ZoneId zone() {
        long now = clock.getAsLong();
        if (now - zoneAt > 60_000) {
            try { zone = ZoneId.of(eco.admin.timeZone().join()); } catch (RuntimeException ignored) { }
            zoneAt = now;
        }
        return zone;
    }

    private String date(long ts) {
        return DateTimeFormatter.ofPattern("dd/MM HH:mm").withZone(zone()).format(Instant.ofEpochMilli(ts));
    }

    private String day(long ts) {
        return DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(zone()).format(Instant.ofEpochMilli(ts));
    }

    static String money(long v) {
        String s = Long.toString(Math.abs(v));
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            if (i > 0 && (s.length() - i) % 3 == 0) b.append(' ');
            b.append(s.charAt(i));
        }
        return (v < 0 ? "-" : "") + b + (Math.abs(v) <= 1 ? " écu" : " écus");
    }

    private static String clip(String s, int max) { return s == null ? "" : (s.length() <= max ? s : s.substring(0, Math.max(0, max - 1)) + "…"); }

    static String statusFr(String s) {
        return switch (s) {
            case "PENDING" -> "En attente"; case "ACTIVE" -> "Active"; case "SUSPENDED" -> "Suspendue"; case "CLOSED" -> "Fermée";
            case "PAID" -> "Payée"; case "REFUSED" -> "Refusée"; case "CANCELLED" -> "Annulée"; case "OVERDUE" -> "En retard";
            case "ACCEPTED" -> "Acceptée"; case "OPEN" -> "Ouverte"; case "CHANGES_REQUESTED" -> "Modifications demandées"; case "DUE" -> "À régler";
            case "WAIVED" -> "Exonérée"; case "REMOVED" -> "Retirée"; default -> s;
        };
    }

    static String roleFr(CompanyRole r) { return switch (r) { case OWNER -> "Propriétaire"; case MANAGER -> "Gérant"; case EMPLOYEE -> "Employé"; }; }

    static String permFr(Permission p) {
        return switch (p) {
            case MANAGE_EMPLOYEES -> "Gérer les employés"; case MANAGE_SALARIES -> "Gérer les salaires";
            case MANAGE_PERMISSIONS -> "Gérer les permissions"; case MANAGE_FINANCES -> "Gérer les finances";
            case MANAGE_ANNOUNCEMENTS -> "Gérer toutes les annonces"; case PUBLISH_ANNOUNCEMENTS -> "Publier des annonces";
            case VIEW_FINANCES -> "Voir les finances"; case ISSUE_INVOICES -> "Émettre des factures";
            case CASHIER -> "Tenir la caisse"; case MANAGE_STOCK -> "Gérer le stock"; case VIEW_ACCOUNTING -> "Comptabilité";
            case OPEN_ACCOUNTS -> "Ouvrir les comptes (banque)";
        };
    }

    static String categoryFr(AnnouncementCategory c) {
        return switch (c) {
            case RECRUITMENT -> "Recrutement"; case PROMOTION -> "Promotion"; case OPENING -> "Ouverture"; case CLOSING -> "Fermeture";
            case EVENT -> "Événement"; case OFFER -> "Offre"; case SUPPLIERS -> "Fournisseurs"; case MEETING -> "Réunion";
            case INSTRUCTION -> "Consigne"; case INFO -> "Information"; case ORGANIZATION -> "Organisation";
        };
    }

    static String taxFr(TaxKind k) {
        return switch (k) { case BUSINESS_INCOME -> "Taxe entreprises"; case PERSONAL_INCOME -> "Taxe revenus personnels"; case SALARY -> "Taxe salaires"; };
    }

    static String norm(String s) {
        return Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFD).replaceAll("\\p{M}", "").trim().toLowerCase(Locale.ROOT);
    }

    static String pct(int bp) { return String.format(Locale.ROOT, "%.2f %%", bp / 100.0).replace('.', ','); }

    static String periodText(int minutes) {
        return minutes == TaxPeriods.WEEKLY ? "hebdomadaire (dimanche 00h00)" : minutes % 1440 == 0 ? "tous les " + (minutes / 1440) + " jour(s)" : minutes + " minutes";
    }

    private Member self(Actor a, long cid) {
        if (a.isCouncil()) return PermissionManager.councilMember(cid);
        return eco.employees.members(a, cid).join().stream().filter(m -> m.player().equals(a.id())).findFirst().orElse(null);
    }

    private static boolean can(Actor a, Member m, Permission p) { return a.admin() || (m != null && PermissionManager.has(m, p)); }

    private static String arg(Map<String, String> g, String k) { return g.getOrDefault(k, "").trim(); }

    private static long lng(Map<String, String> g, String k) {
        try { return Long.parseLong(arg(g, k)); } catch (NumberFormatException e) { throw new EconomyException("BAD_ARG", "Paramètre invalide : " + k); }
    }

    private static UUID uuid(Map<String, String> g, String k) {
        try { return UUID.fromString(arg(g, k)); } catch (IllegalArgumentException e) { throw new EconomyException("BAD_ARG", "Paramètre invalide : " + k); }
    }

    /** Montant entier strictement positif (espaces tolérés). */
    static long amount(String s) {
        String t = s == null ? "" : s.replaceAll("[\\s\\u00a0\\u202f]", "").replace("écus", "").replace("écu", "").replace("PO", "").replace("po", "");
        if (!t.matches("\\d{1,13}")) throw new EconomyException("BAD_AMOUNT", "Montant invalide (nombre entier positif attendu).");
        long v = Long.parseLong(t);
        if (v <= 0) throw new EconomyException("BAD_AMOUNT", "Le montant doit être supérieur à 0.");
        return v;
    }

    static long amountOrZero(String s) { return s == null || s.isBlank() ? 0 : (s.trim().equals("0") ? 0 : amount(s)); }

    private static int intArg(String s, String name) {
        try { return Integer.parseInt(s == null ? "" : s.trim()); } catch (NumberFormatException e) { throw new EconomyException("BAD_ARG", name + " : nombre entier attendu."); }
    }

    static int rateBp(String s) {
        try {
            return new BigDecimal((s == null ? "" : s).replace(',', '.').replace("%", "").trim()).movePointRight(2).setScale(0, RoundingMode.HALF_UP).intValueExact();
        } catch (RuntimeException e) { throw new EconomyException("BAD_RATE", "Taux invalide (ex : 10 ou 12,5)."); }
    }

    private Long expiryFromDays(String s) {
        if (s == null || s.isBlank()) return null;
        int d = intArg(s, "Expiration (jours)");
        if (d < 1 || d > 365) throw new EconomyException("BAD_EXPIRY", "Expiration : 1 à 365 jours.");
        return clock.getAsLong() + d * DAY;
    }

    private AnnouncementCategory category(String s) {
        if (s == null || s.isBlank()) return AnnouncementCategory.INFO;
        String n = norm(s);
        for (AnnouncementCategory c : AnnouncementCategory.values())
            if (n.equals(norm(c.name())) || n.equals(norm(categoryFr(c)))) return c;
        throw new EconomyException("BAD_TEXT", "Catégorie inconnue. Valeurs : " + categoryList());
    }

    static String categoryList() {
        StringJoiner j = new StringJoiner(", ");
        for (AnnouncementCategory c : AnnouncementCategory.values()) j.add(categoryFr(c));
        return j.toString();
    }

    private static final java.util.regex.Pattern HIBOU_NUMBER = java.util.regex.Pattern.compile("^(?:(?:#|n°|no\\.?|n\\.)\\s*)?(\\d{1,9})$", java.util.regex.Pattern.CASE_INSENSITIVE);

    /** Numéro de hibou saisi ("7", "0007", "#7", "n°7"), ou vide si ce n'en est pas un. */
    private static OptionalInt hibouNumber(String raw) {
        java.util.regex.Matcher m = HIBOU_NUMBER.matcher(raw == null ? "" : raw.trim());
        return m.matches() ? OptionalInt.of(Integer.parseInt(m.group(1))) : OptionalInt.empty();
    }

    /**
     * Joueur désigné par son numéro de hibou (si le mod Hibou est là) ou par son nom RP « Prénom Nom ».
     * Le pseudo Minecraft n'est jamais montré ni demandé aux joueurs ; seule l'administration peut encore l'utiliser (modération).
     */
    private PlayerManager.PlayerRef player(Actor a, String name) {
        if (hibou.available()) {
            OptionalInt n = hibouNumber(name);
            if (n.isPresent()) return playerByHibou(n.getAsInt());
        }
        List<PlayerManager.PlayerRef> rp = eco.players.findByRpName(name).join();
        if (rp.size() == 1) return rp.get(0);
        if (rp.size() > 1) throw new EconomyException("AMBIGUOUS", "Plusieurs citoyens portent ce nom"
                + (hibou.available() ? " : utilisez le numéro de hibou (ex : 0007)." : " : précisez avec un autre moyen."));
        if (a.admin()) {
            Optional<PlayerManager.PlayerRef> byPseudo = eco.players.findByName(name).join();
            if (byPseudo.isPresent()) return byPseudo.get();
        }
        throw new EconomyException("TARGET_UNKNOWN", "Citoyen introuvable : écrivez son nom RP (« Prénom Nom »)"
                + (hibou.available() ? " ou son numéro de hibou" : "") + ". Il doit avoir fait son recensement : " + clip(name, 20));
    }

    /** Nom RP d'un joueur, le seul nom montré aux joueurs. */
    private String rp(UUID id) { return eco.players.displayName(id).join(); }
    private String rp(PlayerManager.PlayerRef p) { return rp(p.uuid()); }

    private PlayerManager.PlayerRef playerByHibou(int number) {
        UUID id = hibou.findByNumber(number).orElseThrow(() -> new EconomyException("TARGET_UNKNOWN", "Aucun hibou ne porte le numéro " + HibouDirectory.format(number) + "."));
        return eco.players.findByUuid(id).join()
                .orElseThrow(() -> new EconomyException("TARGET_UNKNOWN", "Le propriétaire du hibou " + HibouDirectory.format(number) + " ne s'est pas encore connecté à l'économie."));
    }

    /** Destinataire d'une facture à un joueur : numéro de hibou ou nom RP. */
    private PlayerManager.PlayerRef invoiceRecipient(Actor a, String raw) { return player(a, raw); }

    private String hibouTag(String playerUuid) {
        if (!hibou.available()) return "";
        try {
            int n = hibou.numberOf(UUID.fromString(playerUuid));
            return n > 0 ? " (hibou n°" + HibouDirectory.format(n) + ")" : "";
        } catch (IllegalArgumentException e) { return ""; }
    }

    private Company companyByName(String name) {
        return eco.companies.findActiveByName(name).join().orElseThrow(() -> new EconomyException("TARGET_UNKNOWN", "Entreprise active introuvable : " + clip(name, 30)));
    }

    /** "@Nom" = entreprise, sinon joueur (nom RP ou numéro de hibou). */
    private AccountRef recipient(Actor a, String s) {
        String t = s == null ? "" : s.trim();
        if (t.startsWith("@")) return AccountRef.business(companyByName(t.substring(1)).id());
        return AccountRef.personal(player(a, t).uuid());
    }

    /** Identifiant de transaction derive du joueur, de l'action et du jeton de l'ecran : un double clic ne deplace l'argent qu'une fois. */
    private UUID txId(Actor a, Map<String, String> g, String action) {
        String n = g.get("_n");
        if (n == null || n.isBlank()) return UUID.randomUUID();
        return UUID.nameUUIDFromBytes((a.id() + ":" + n + ":" + action).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private void requireAdmin(Actor a) { if (!a.admin()) throw new EconomyException("FORBIDDEN", "Réservé à l'administration."); }

    // ================================================================== ecrans joueur

    private ViewBuilder vMain(Actor a, Map<String, String> args) {
        long bal = eco.bank.personalBalance(a).join();
        long unread = eco.notifications.unreadCount(a.id()).join();
        ViewBuilder b = vb("main", "Citizen Economy", args);
        b.h("Bienvenue, " + rp(a.id()));
        b.g("Solde personnel : " + money(bal));
        if (unread > 0) b.r("Notifications non lues : " + unread); else b.m("Aucune nouvelle notification.");
        b.blank();
        b.m("Pièces : bronze 1 · argent 10 · or 100 · platine 1 000 écus");
        b.button(ViewBuilder.nav("Banque", "bank")).button(ViewBuilder.nav("Mes entreprises", "companies"))
                .button(ViewBuilder.nav("Annonces", "board")).button(ViewBuilder.nav("Services demandés", "svc_board")).button(ViewBuilder.nav("Mes factures", "invoices"))
                .button(ViewBuilder.nav("Mes impôts", "tax")).button(ViewBuilder.nav("Notifications", "notifs"))
                .button(ViewBuilder.nav("Créer une entreprise", "create")).button(ViewBuilder.nav("Ma fiche de citoyen", "census"))
                .button(b.act("Journal du royaume", "ext.journal"));
        if (eco.census.canCensus(a).join()) b.button(ViewBuilder.nav("Recensement des citoyens", "adm_census"));
        if (!eco.academy.academiesOf(a).join().isEmpty()) b.button(ViewBuilder.nav("Académie", "academy"));
        if (a.admin()) b.button(ViewBuilder.nav("Administration", "admin")).button(ViewBuilder.nav("Trésorerie royale", "treasury"));
        return b;
    }

    private void historyLines(ViewBuilder b, List<LedgerLine> hist) {
        if (hist.isEmpty()) b.m("Aucune opération.");
        for (LedgerLine l : hist)
            b.line(date(l.createdAt()) + "  " + (l.delta() > 0 ? "+" : "") + money(l.delta()) + "  " + clip(l.description(), 28) + "  (solde " + money(l.balanceAfter()) + ")",
                    l.delta() > 0 ? "n" : "r");
    }

    private ViewBuilder vBank(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("bank", "Banque personnelle", args);
        if (a.isCouncil()) {
            b.r("Le Conseil royal n'a pas de compte personnel : utilisez la Trésorerie royale.");
            b.button(ViewBuilder.nav("Retour", "main")).button(ViewBuilder.nav("Trésorerie royale", "treasury"));
            return b;
        }
        b.g("Solde : " + money(eco.bank.personalBalance(a).join()));
        boolean premium = eco.savings.premium(a.id()).join();
        b.m(premium ? "Compte Premium : aucune limite d'argent." : "Compte basique (gratuit) : plafond de " + money(SavingsManager.BASIC_LIMIT) + ". Le Premium se demande à la banque.");
        AcademyCoinManager.Progress prog = eco.academyCoins.progress(a.id()).join();
        if (prog != null)
            b.m("Élève de l'Académie : 1 pièce académique par heure de jeu, à échanger à la banque (" + money(AcademyCoinManager.STUDENT_PRICE)
                    + " la pièce). Prochaine pièce dans " + (AcademyCoinManager.MINUTES_PER_COIN - prog.minutes()) + " min · " + prog.coinsTotal() + " gagnée(s).");
        Optional<SavingsManager.Livret> lv = eco.savings.livret(a.id()).join();
        if (lv.isPresent()) {
            SavingsManager.Rates r = lv.get().rates();
            b.g("Livret A : " + money(lv.get().balance()) + " (plafond " + money(SavingsManager.SAVINGS_MAX) + ")");
            b.m("Rendement " + pct(r.rateBp()) + " par jour, dont " + pct(r.feeBp()) + " du rendement prélevé par la banque.");
            for (SavingsManager.Entry e : eco.savings.entries(a.id(), 4).join())
                b.line(date(e.at()) + "  " + (e.delta() > 0 ? "+" : "") + money(e.delta()) + "  " + e.note() + "  (livret " + money(e.balanceAfter()) + ")", e.delta() > 0 ? "n" : "r");
        }
        List<HouseManager.House> myHouses = eco.houses.mine(a.id()).join();
        if (!myHouses.isEmpty()) {
            b.h("Mes maisons");
            for (HouseManager.House h : myHouses) {
                String hid = Long.toString(h.id());
                if ("OFFER".equals(h.status()))
                    b.line("Offre : « " + h.name() + " » pour " + money(h.rent()) + " par semaine (porte en " + h.doorX() + " " + h.doorY() + " " + h.doorZ() + ")", "g",
                            ViewBuilder.confirm(b.act("Accepter", "house.accept", "hid", hid), "Louer « " + h.name() + " » ? " + money(h.rent())
                                    + " sont payés maintenant pour la 1re semaine, puis chaque samedi à 22 h. Si le loyer n'est pas payé, vous perdez la maison."),
                            b.act("Refuser", "house.refuse", "hid", hid));
                else
                    b.line("« " + h.name() + " » · " + money(h.rent()) + " chaque samedi à 22 h · payé jusqu'au " + date(h.paidUntil()), "n",
                            ViewBuilder.confirm(b.act("Rendre la maison", "house.leave", "hid", hid), "Rendre « " + h.name() + " » ? Le loyer déjà payé n'est pas remboursé."));
            }
        }
        List<LoanManager.Loan> loans = eco.loans.mine(a.id()).join();
        if (!loans.isEmpty()) {
            b.h("Mes prêts");
            for (LoanManager.Loan l : loans) {
                if ("OFFER".equals(l.status())) {
                    b.line("Offre n°" + l.id() + " : " + money(l.principal()) + " prêtés, " + money(l.totalDue()) + " à rendre en " + l.days() + " jours ("
                                    + money(l.dailyAmount()) + " prélevés chaque jour, taux " + pct(l.rateBp()) + ")", "g",
                            ViewBuilder.confirm(b.act("Accepter", "bank.loan.accept", "l", Long.toString(l.id())),
                                    "Accepter le prêt ? " + money(l.principal()) + " arrivent sur votre compte ; " + money(l.dailyAmount())
                                            + " seront prélevés chaque jour jusqu'à " + money(l.totalDue()) + ". Si vous n'êtes plus whitelist, la banque reprend le reste dû."),
                            b.act("Refuser", "bank.loan.refuse", "l", Long.toString(l.id())));
                } else {
                    b.line("Prêt n°" + l.id() + " : reste " + money(l.remaining()) + " sur " + money(l.totalDue()) + " · " + money(l.dailyAmount()) + " prélevés chaque jour"
                                    + (l.missedDays() > 0 ? " · " + l.missedDays() + " échéance(s) manquée(s)" : ""), l.missedDays() > 0 ? "r" : "n",
                            ViewBuilder.confirm(b.act("Rembourser maintenant", "bank.loan.repay", "l", Long.toString(l.id())),
                                    "Rembourser maintenant ce qui reste (" + money(l.remaining()) + ", ou tout votre solde s'il est plus petit) ?"));
                }
            }
        }
        b.h("Dernières opérations");
        historyLines(b, eco.bank.personalHistory(a, 12, 0).join());
        b.field("f_amount", "Montant (écus)", "", 14).field("f_target", "Destinataire (" + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + ")", "", 32).field("f_desc", "Description", "", 80);
        b.button(ViewBuilder.nav("Retour", "main")).button(b.act("Déposer", "bank.deposit")).button(b.act("Retirer", "bank.withdraw")).button(b.act("Virer", "bank.transfer"));
        if (lv.isPresent()) b.button(b.act("Verser sur le Livret", "bank.sav.deposit")).button(b.act("Retirer du Livret", "bank.sav.withdraw"));
        return b;
    }

    private static final int CLIENT_PAGE = 8;

    private ViewBuilder vBankClients(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("bank_clients", "Clients de la banque", args);
        long bank = eco.savings.bank().join().orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        String q = args.containsKey("q") ? arg(args, "q") : arg(args, "f_q");
        int pg = 0;
        try { pg = Math.max(0, Integer.parseInt(arg(args, "pg"))); } catch (NumberFormatException ignored) { }
        SavingsManager.Rates r = eco.savings.rates().join();
        List<SavingsManager.Client> rows = eco.savings.clients(a, q, CLIENT_PAGE + 1, pg * CLIENT_PAGE).join();
        b.m("Livret A gratuit à l'ouverture · Premium : " + money(r.premiumPrice()) + " prélevés sur le compte du joueur au profit de la banque.");
        b.m("Rendement " + pct(r.rateBp()) + " par jour, prélèvement " + pct(r.feeBp()) + " du rendement.");
        if (rows.isEmpty()) b.m("Aucun joueur trouvé.");
        for (int i = 0; i < Math.min(CLIENT_PAGE, rows.size()); i++) {
            SavingsManager.Client c = rows.get(i);
            List<View.Btn> btns = new ArrayList<>();
            if (!c.hasLivret()) btns.add(b.act("Livret A", "bank.livret.open", "p", c.uuid().toString(), "q", q, "pg", Integer.toString(pg)));
            if (!c.premium()) btns.add(ViewBuilder.confirm(b.act("Premium", "bank.premium.open", "p", c.uuid().toString(), "q", q, "pg", Integer.toString(pg)),
                    "Ouvrir un compte Premium à " + c.name() + " ? " + money(r.premiumPrice()) + " seront prélevés sur son compte."));
            b.line(c.name() + " · " + (c.premium() ? "Premium" : "basique") + " · compte " + money(c.balance())
                    + (c.hasLivret() ? " · Livret A " + money(c.livret()) : " · pas de Livret A"), c.premium() || c.hasLivret() ? "g" : "n", btns.toArray(new View.Btn[0]));
        }
        b.field("f_q", "Chercher un citoyen (nom RP)", q, 32);
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(bank))).button(b.act("Chercher", "bank.search"));
        if (pg > 0) b.button(b.act("Précédent", "bank.search", "q", q, "pg", Integer.toString(pg - 1)));
        if (rows.size() > CLIENT_PAGE) b.button(b.act("Suivant", "bank.search", "q", q, "pg", Integer.toString(pg + 1)));
        return b;
    }

    private ViewBuilder vBankRates(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("bank_rates", "Taux et tarifs de la banque", args);
        long bank = eco.savings.bank().join().orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        SavingsManager.Rates r = eco.savings.rates().join();
        b.m("Taux d'épargne : rendement du Livret A versé chaque jour (plafond fixé par l'administration : " + pct(r.maxRateBp()) + " par jour).");
        b.m("Prélèvement : part du rendement gardée par la banque. Le reste va au client. Le Trésor royal paie le rendement brut.");
        b.m("Prix du Premium : payé par le joueur à la banque à l'ouverture.");
        b.field("f_rate", "Taux d'épargne du Livret A, % par jour", rateText(r.rateBp()), 7)
                .field("f_fee", "Prélèvement de la banque, % du rendement", rateText(r.feeBp()), 7)
                .field("f_price", "Prix du compte Premium (écus)", Long.toString(r.premiumPrice()), 12);
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(bank))).button(b.act("Enregistrer", "bank.rates.save"));
        if (a.admin()) {
            b.field("f_max", "Administrateur : plafond du taux, % par jour", rateText(r.maxRateBp()), 7);
            b.button(b.act("Fixer le plafond", "bank.maxrate"));
        }
        return b;
    }

    // ------------------------------------------------------------------ prets (banque, embleme BAN)

    private static String loanStatus(String s) {
        return switch (s) {
            case "OFFER" -> "offre en attente";
            case "ACTIVE" -> "en cours";
            case "REPAID" -> "remboursé";
            case "RECOVERED" -> "repris (plus whitelist)";
            case "REFUSED" -> "refusé par le joueur";
            default -> "annulé";
        };
    }

    private ViewBuilder vLoans(Actor a, Map<String, String> args) {
        boolean closed = "1".equals(args.get("closed"));
        long bank = eco.savings.bank().join().orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        String ids = Long.toString(bank);
        ViewBuilder b = vb("loans", closed ? "Prêts terminés" : "Prêts de la banque", args);
        List<LoanManager.Loan> list = eco.loans.ofBank(a, closed).join();
        if (!closed) {
            long owed = list.stream().filter(l -> "ACTIVE".equals(l.status())).mapToLong(LoanManager.Loan::remaining).sum();
            long n = list.stream().filter(l -> "ACTIVE".equals(l.status())).count();
            b.g(n + " prêt(s) en cours · " + money(owed) + " encore dus à la banque");
            b.m("L'échéance est prélevée chaque jour sur le compte du joueur. S'il n'est plus whitelist, le reste dû est repris sur son compte puis son Livret A.");
        }
        if (list.isEmpty()) b.m(closed ? "Aucun prêt terminé." : "Aucun prêt en cours.");
        for (LoanManager.Loan l : list) {
            String lid = Long.toString(l.id());
            List<View.Btn> btns = new ArrayList<>();
            btns.add(ViewBuilder.nav("Détail", "loan", "id", ids, "l", lid));
            if ("OFFER".equals(l.status())) btns.add(ViewBuilder.confirm(b.act("Annuler", "loan.cancel", "l", lid), "Retirer l'offre de prêt n°" + l.id() + " ?"));
            String info = switch (l.status()) {
                case "ACTIVE" -> "reste " + money(l.remaining()) + " / " + money(l.totalDue()) + " · " + money(l.dailyAmount()) + "/jour"
                        + (l.missedDays() > 0 ? " · " + l.missedDays() + " manquée(s)" : "");
                case "OFFER" -> "offre : " + money(l.principal()) + " sur " + l.days() + " j à " + pct(l.rateBp());
                case "RECOVERED" -> "repris " + money(l.repaid()) + (l.loss() > 0 ? " · perte " + money(l.loss()) : "");
                default -> loanStatus(l.status()) + " · " + money(l.repaid()) + " remboursés";
            };
            b.line("n°" + l.id() + " · " + l.playerName() + hibouTag(l.player().toString()) + " · " + info + " · risque " + l.riskScore(),
                    l.missedDays() > 0 || l.loss() > 0 ? "r" : ("OFFER".equals(l.status()) ? "m" : "n"), btns.toArray(new View.Btn[0]));
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", ids));
        if (closed) { b.button(ViewBuilder.nav("Prêts en cours", "loans", "id", ids)); return b; }
        b.button(ViewBuilder.nav("Prêts terminés", "loans", "id", ids, "closed", "1"));
        b.field("f_player", "Citoyen (" + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + ")", arg(args, "f_player"), 32).field("f_amount", "Montant prêté (écus)", "", 14).field("f_days", "Durée (jours, 1 à " + LoanManager.MAX_DAYS + ")", "14", 3);
        b.button(b.act("Évaluer le risque", "loan.eval"));
        return b;
    }

    private ViewBuilder vLoanNew(Actor a, Map<String, String> args) {
        long bank = eco.savings.bank().join().orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        String ids = Long.toString(bank);
        UUID p = uuid(args, "p");
        long amt = lng(args, "amt");
        int days = (int) lng(args, "days");
        ViewBuilder b = vb("loan_new", "Nouveau prêt", args);
        LoanManager.Risk r = eco.loans.risk(a, p, amt, days).join();
        b.h(rp(p) + " — " + money(amt) + " sur " + days + " jour(s)");
        b.line("Risque : " + r.score() + " / 100 (" + r.level() + ")", r.score() < 25 ? "g" : r.score() < 50 ? "n" : "r");
        b.m("Épargne (compte + Livret A) : " + money(r.wealth()) + " · revenus des 30 derniers jours : " + money(r.income30()));
        for (LoanManager.Factor f : r.factors())
            b.line((f.points() > 0 ? "+" : "") + f.points() + "  " + f.label(), f.points() > 0 ? "r" : "g");
        if (r.factors().isEmpty()) b.m("Pas encore d'historique financier : risque moyen.");
        b.g("Taux conseillé : " + pct(r.suggestedRateBp()) + " sur la durée du prêt");
        String rate = args.containsKey("f_rate") && !arg(args, "f_rate").isBlank() ? arg(args, "f_rate") : rateText(r.suggestedRateBp());
        int rateBp;
        try { rateBp = pctBp(rate); } catch (RuntimeException e) { rateBp = r.suggestedRateBp(); }
        long total = amt + (amt * rateBp + 9_999) / 10_000;
        b.m("Avec ce taux : " + money(total) + " à rembourser, soit " + money((total + days - 1) / days) + " prélevés chaque jour.");
        b.field("f_amount", "Montant prêté (écus)", Long.toString(amt), 14).field("f_days", "Durée (jours)", Integer.toString(days), 3)
                .field("f_rate", "Taux d'emprunt, % sur la durée du prêt", rate, 7);
        b.button(ViewBuilder.nav("Retour", "loans", "id", ids)).button(b.act("Recalculer", "loan.eval"))
                .button(ViewBuilder.confirm(b.act("Proposer le prêt", "loan.offer"), "Proposer ce prêt à " + rp(p) + " ? Il devra l'accepter dans sa banque."));
        return b;
    }

    private ViewBuilder vLoan(Actor a, Map<String, String> args) {
        long bank = eco.savings.bank().join().orElseThrow(() -> new EconomyException("NO_BANK", "Aucune entreprise « banque » active."));
        LoanManager.Loan l = eco.loans.get(a, lng(args, "l")).join();
        ViewBuilder b = vb("loan", "Prêt n°" + l.id(), args);
        b.h(l.playerName() + " — " + loanStatus(l.status()));
        b.n("Prêté : " + money(l.principal()) + " · taux " + pct(l.rateBp()) + " · " + l.days() + " jours · à rendre : " + money(l.totalDue()));
        b.n("Remboursé : " + money(l.repaid()) + " · reste : " + money(l.remaining()) + " · échéance : " + money(l.dailyAmount()) + " par jour");
        b.m("Risque à l'offre : " + l.riskScore() + " / 100 · échéances manquées : " + l.missedDays() + (l.loss() > 0 ? " · perte : " + money(l.loss()) : "")
                + " · offert le " + date(l.createdAt()) + (l.acceptedAt() > 0 ? " · accepté le " + date(l.acceptedAt()) : ""));
        b.h("Mouvements");
        List<LoanManager.Entry> es = eco.loans.entries(a, l.id()).join();
        if (es.isEmpty()) b.m("Aucun mouvement.");
        for (LoanManager.Entry e : es) {
            String k = switch (e.kind()) {
                case "DISBURSE" -> "Versé au joueur"; case "PAYMENT" -> "Échéance"; case "EARLY" -> "Anticipé";
                case "MISSED" -> "Manqué"; case "RECOVERY" -> "Repris"; default -> "Perte";
            };
            b.line(date(e.at()) + "  " + k + "  " + money(e.amount()) + "  " + e.note(), e.kind().equals("MISSED") || e.kind().equals("LOSS") ? "r" : "n");
        }
        b.button(ViewBuilder.nav("Retour", "loans", "id", Long.toString(bank)));
        if ("OFFER".equals(l.status())) b.button(ViewBuilder.confirm(b.act("Annuler l'offre", "loan.cancel"), "Retirer cette offre de prêt ?"));
        return b;
    }

    private static int days(String raw) {
        try {
            int d = Integer.parseInt(raw.trim());
            if (d < 1 || d > LoanManager.MAX_DAYS) throw new NumberFormatException();
            return d;
        } catch (NumberFormatException e) { throw new EconomyException("BAD_DAYS", "Durée invalide (1 à " + LoanManager.MAX_DAYS + " jours)."); }
    }

    private static String rateText(int bp) { return pct(bp).replace(" %", "").replace(",00", ""); }

    private ViewBuilder vCreate(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("create", "Créer une entreprise", args);
        List<CompanyRequest> reqs = eco.companies.myRequests(a.id()).join();
        CompanyRequest toFix = null;
        b.h("Mes demandes");
        if (reqs.isEmpty()) b.m("Aucune demande pour le moment.");
        for (CompanyRequest r : reqs) {
            b.line("« " + r.name() + " » : " + statusFr(r.status().name()), r.status() == RequestStatus.REFUSED ? "r" : "n");
            if (r.adminNote() != null && !r.adminNote().isBlank()) b.m("   Note de l'administration : " + clip(r.adminNote(), 90));
            if (r.status() == RequestStatus.CHANGES_REQUESTED && toFix == null) toFix = r;
        }
        b.blank();
        b.field("f_name", "Nom (3-32)", toFix == null ? "" : toFix.name(), 32).field("f_sector", "Secteur d'activité", toFix == null ? "" : toFix.sector(), 32)
                .field("f_desc", "Description", toFix == null ? "" : toFix.description(), 200).field("f_emblem", "Emblème (3 lettres) : " + Emblems.keys(), toFix == null ? "" : toFix.emblem(), 40);
        b.button(ViewBuilder.nav("Retour", "main")).button(b.act("Envoyer la demande", "req.submit"));
        if (toFix != null) b.button(b.act("Renvoyer la demande corrigée", "req.update", "r", Long.toString(toFix.id())));
        return b;
    }

    private ViewBuilder vCompanies(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("companies", a.isCouncil() ? "Entreprises du royaume" : "Mes entreprises", args);
        List<Company> list = a.isCouncil() ? eco.companies.listAll(a).join() : eco.companies.companiesOf(a.id()).join();
        if (list.isEmpty()) b.m("Vous ne faites partie d'aucune entreprise.");
        for (Company c : list) b.line(c.name() + "  (" + c.matricule() + ")  [" + statusFr(c.status().name()) + "]  " + c.sector(), c.status() == CompanyStatus.ACTIVE ? "n" : "r",
                ViewBuilder.nav("Ouvrir", "company", "id", Long.toString(c.id())));
        b.button(ViewBuilder.nav("Retour", "main")).button(ViewBuilder.nav("Créer une entreprise", "create"));
        if (!a.isCouncil()) {
            b.button(ViewBuilder.nav("Ma banque", "bank"));
            if (!eco.academy.academiesOf(a).join().isEmpty()) b.button(ViewBuilder.nav("Académie", "academy"));
        }
        if (a.isCouncil()) b.button(ViewBuilder.nav("Administration", "admin")).button(ViewBuilder.nav("Trésorerie royale", "treasury"));
        return b;
    }

    private ViewBuilder vCompany(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("company", c.name(), args);
        b.g(c.name() + " — " + c.sector() + " [" + statusFr(c.status().name()) + "]");
        b.m("Matricule : " + c.matricule() + "  (à communiquer pour être payé ou facturé)");
        if (!c.description().isBlank()) b.n(clip(c.description(), 100));
        if (!c.emblem().isBlank() && c.emblem() != null) b.m("Emblème : " + Emblems.label(c.emblem()));
        b.m("Créée le " + day(c.createdAt()) + (me != null ? " · Vous : " + roleFr(me.role()) + " (" + me.grade() + ")" : ""));
        if (c.status() != CompanyStatus.ACTIVE && c.statusReason() != null) b.r("Motif : " + clip(c.statusReason(), 90));
        if (can(a, me, Permission.VIEW_FINANCES)) {
            b.g("Solde de la caisse : " + money(eco.bank.businessBalance(a, cid).join()));
            BankManager.CompanyStats w = eco.bank.companyStats(a, cid, clock.getAsLong() - 7 * DAY).join();
            BankManager.CompanyStats all = eco.bank.companyStats(a, cid, 0).join();
            b.n("7 derniers jours : CA " + money(w.revenue()) + " · bénéfice " + money(w.profit()));
            b.n("Depuis la création : CA " + money(all.revenue()) + " · bénéfice " + money(all.profit()));
        }
        String ids = Long.toString(cid);
        b.button(ViewBuilder.nav("Retour", "companies")).button(ViewBuilder.nav("Employés", "employees", "id", ids))
                .button(ViewBuilder.nav("Annonces", "cboard", "id", ids)).button(ViewBuilder.nav("Factures", "cinvoices", "id", ids));
        if (can(a, me, Permission.VIEW_FINANCES)) b.button(ViewBuilder.nav("Finances", "cbank", "id", ids)).button(ViewBuilder.nav("Impôts", "ctax", "id", ids));
        if (can(a, me, Permission.CASHIER) || canRead(a, me)) b.button(ViewBuilder.nav("Caisse", "pos", "id", ids)).button(ViewBuilder.nav("Stock", "stock", "id", ids));
        if (can(a, me, Permission.VIEW_ACCOUNTING)) b.button(ViewBuilder.nav("Comptabilité", "acct", "id", ids));
        if (me != null || a.admin()) b.button(ViewBuilder.nav("Services", "svc_company", "id", ids));
        if (can(a, me, Permission.MANAGE_STOCK)) b.button(ViewBuilder.nav("Rachat de minerais", "buyback", "id", ids));
        if ("JOU".equals(c.emblem()) && c.status() == CompanyStatus.ACTIVE && (me != null || a.admin()))
            b.button(b.act("Rédaction du journal", "ext.journal", "id", ids)).button(ViewBuilder.nav("Articles du journal", "jou", "id", ids));
        if (AcademyManager.isAcademy(c) && (me != null || a.admin())) b.button(ViewBuilder.nav("Académie", "acad", "id", ids));
        if (HouseManager.EMBLEM.equalsIgnoreCase(c.emblem() == null ? "" : c.emblem().trim()) && (me != null || a.admin())) b.button(ViewBuilder.nav("Maisons", "houses", "id", ids));
        if (me != null && c.status() == CompanyStatus.ACTIVE)
            b.button(eco.grades.onDuty(a.id(), c.id()).join() ? b.act("Fin de mon service", "shift.end", "id", ids) : b.act("Prendre mon service", "shift.start", "id", ids));
        if ("BAN".equals(c.emblem()) && c.status() == CompanyStatus.ACTIVE) {
            if (can(a, me, Permission.OPEN_ACCOUNTS)) b.button(ViewBuilder.nav("Clients de la banque", "bank_clients", "id", ids));
            if (a.admin() || (me != null && me.role() == CompanyRole.OWNER)) b.button(ViewBuilder.nav("Taux et tarifs", "bank_rates", "id", ids));
            if (can(a, me, Permission.OPEN_ACCOUNTS) || can(a, me, Permission.MANAGE_FINANCES)) {
                b.button(ViewBuilder.nav("Prêts", "loans", "id", ids));
                b.button(ViewBuilder.confirm(b.act("Racheter les pièces académiques", "bank.acadcoins", "id", ids),
                        "Racheter toutes les pièces académiques de votre inventaire ? La banque reçoit " + money(AcademyCoinManager.VALUE)
                                + " par pièce (pensez à donner " + money(AcademyCoinManager.STUDENT_PRICE) + " par pièce à l'élève)."));
            }
        }
        return b;
    }

    // ------------------------------------------------------------------ maisons (agent immobilier, embleme IMM)

    private ViewBuilder vHouses(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        String ids = Long.toString(cid);
        Company c = eco.companies.get(a, cid).join();
        ViewBuilder b = vb("houses", "Maisons — " + c.name(), args);
        List<HouseManager.House> hs = eco.houses.forAgency(a, cid).join();
        long free = hs.stream().filter(h -> "FREE".equals(h.status())).count();
        b.g(hs.size() + " maison(s) · " + free + " libre(s). Les admins ajoutent les maisons avec /cmaison ; elles apparaissent ici automatiquement.");
        b.m("Loyer prélevé chaque samedi à 22 h sur le compte du locataire, même hors ligne. Impayé : il perd la maison.");
        if (hs.isEmpty()) b.m("Aucune maison pour l'instant.");
        for (HouseManager.House h : hs) {
            String hid = Long.toString(h.id());
            String where = h.x1() + " " + h.y1() + " " + h.z1() + " → " + h.x2() + " " + h.y2() + " " + h.z2();
            switch (h.status()) {
                case "FREE" -> b.line("n°" + h.id() + " « " + h.name() + " » — libre · " + where, "g", ViewBuilder.nav("Louer", "house_rent", "id", ids, "hid", hid));
                case "OFFER" -> b.line("n°" + h.id() + " « " + h.name() + " » — offre à " + h.tenantName() + hibouTag(h.tenant().toString()) + " · " + money(h.rent()) + "/semaine", "m",
                        ViewBuilder.confirm(b.act("Retirer l'offre", "house.end", "hid", hid), "Retirer l'offre pour « " + h.name() + " » ?"));
                default -> b.line("n°" + h.id() + " « " + h.name() + " » — louée à " + h.tenantName() + hibouTag(h.tenant().toString()) + " · " + money(h.rent()) + "/semaine · payé jusqu'au " + date(h.paidUntil())
                                + (h.agencyId() != cid ? " · autre agence" : ""), "n",
                        ViewBuilder.confirm(b.act("Fin de location", "house.end", "hid", hid), "Mettre fin à la location de « " + h.name() + " » ? " + h.tenantName() + " perdra ses droits."));
            }
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", ids));
        return b;
    }

    private ViewBuilder vHouseRent(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        HouseManager.House h = eco.houses.get(a, cid, lng(args, "hid")).join();
        ViewBuilder b = vb("house_rent", "Louer « " + h.name() + " »", args);
        b.n("Zone " + h.x1() + " " + h.y1() + " " + h.z1() + " → " + h.x2() + " " + h.y2() + " " + h.z2() + " · porte " + h.doorX() + " " + h.doorY() + " " + h.doorZ());
        b.m("Le joueur reçoit l'offre (3 jours) et l'accepte dans sa banque : il paie la 1re semaine, puis chaque samedi à 22 h.");
        b.field("f_player", "Locataire (" + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + ")", arg(args, "f_player"), 32).field("f_rent", "Loyer par semaine (écus)", arg(args, "f_rent"), 12);
        b.button(ViewBuilder.nav("Retour", "houses", "id", Long.toString(cid))).button(b.act("Proposer la location", "house.offer"));
        return b;
    }

    // ------------------------------------------------------------------ grades : objets du metier

    private static String duree(long ms) {
        long min = ms / 60_000L;
        return (min / 60) + " h " + String.format("%02d", min % 60);
    }

    private static final int GRADE_PAGE = 10;

    private ViewBuilder vGrades(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        String ids = Long.toString(cid);
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        boolean manage = can(a, me, Permission.MANAGE_EMPLOYEES);
        ViewBuilder b = vb("grades", "Objets par grade — " + c.name(), args);
        b.button(ViewBuilder.nav("Retour", "employees", "id", ids));
        if (!MetiersWeb.available()) { b.r("Citizen Métiers (1.14.0 ou plus) n'est pas installé sur le serveur."); return b; }
        String metier = MetiersWeb.metier(c.matricule(), c.name(), c.sector(), c.emblem());
        if (metier == null) { b.m("Cette entreprise n'a pas de métier réservé : tous ses membres fabriquent librement."); return b; }
        List<String> all = MetiersWeb.objets(metier);
        Map<String, String> chosen = eco.grades.items(a, cid).join();
        int n = all.size(), maxApp = n * GradeManager.APPRENTI_PCT / 100, maxEmp = n * GradeManager.EMPLOYE_PCT / 100;
        long app = chosen.values().stream().filter("APPRENTI"::equals).count();
        b.h("Métier : " + MetiersWeb.metierName(metier) + " — " + n + " objets réservés");
        b.g("Apprentis : " + app + " / " + maxApp + " objets (30 %) · Employés : " + chosen.size() + " / " + maxEmp + " (70 %, objets des apprentis compris) · Confirmés, gérant et patron : tout.");
        if (chosen.isEmpty()) b.m("Rien n'est encore choisi : pour l'instant tous les grades fabriquent tout le métier. Dès le premier objet choisi, les grades s'appliquent.");
        String q = args.containsKey("q") ? arg(args, "q") : arg(args, "f_q");
        String ql = q.toLowerCase(Locale.ROOT).trim();
        List<String> list = all.stream().filter(it -> ql.isEmpty() || it.contains(ql.replace(' ', '_'))).toList();
        int pg = 0;
        try { pg = Math.max(0, Integer.parseInt(arg(args, "pg"))); } catch (NumberFormatException ignored) { }
        int pages = Math.max(1, (list.size() + GRADE_PAGE - 1) / GRADE_PAGE);
        pg = Math.min(pg, pages - 1);
        for (String it : list.subList(pg * GRADE_PAGE, Math.min(list.size(), (pg + 1) * GRADE_PAGE))) {
            String cur = chosen.getOrDefault(it, "CONFIRME");
            String curFr = switch (cur) { case "APPRENTI" -> "Apprenti et plus"; case "EMPLOYE" -> "Employé et plus"; default -> "Confirmé seulement"; };
            List<View.Btn> btns = new ArrayList<>();
            if (manage) for (String[] gg : new String[][]{{"APPRENTI", "Apprenti"}, {"EMPLOYE", "Employé"}, {"CONFIRME", "Confirmé"}})
                if (!gg[0].equals(cur)) btns.add(b.act(gg[1], "grade.item", "it", it, "g", gg[0], "q", q, "pg", Integer.toString(pg)));
            String nice = it.substring(it.indexOf(':') + 1).replace('_', ' ') + (it.startsWith("minecraft:") ? "" : "  (" + it.substring(0, it.indexOf(':')) + ")");
            b.line(nice + " — " + curFr, "APPRENTI".equals(cur) ? "g" : "EMPLOYE".equals(cur) ? "n" : "m", btns.toArray(new View.Btn[0]));
        }
        if (list.isEmpty()) b.m("Aucun objet ne correspond.");
        b.m("Page " + (pg + 1) + " / " + pages);
        b.field("f_q", "Chercher un objet (nom anglais, ex. sword, iron)", q, 32);
        b.button(b.act("Chercher", "grade.search"));
        if (pg > 0) b.button(b.act("Précédent", "grade.search", "q", q, "pg", Integer.toString(pg - 1)));
        if (pg + 1 < pages) b.button(b.act("Suivant", "grade.search", "q", q, "pg", Integer.toString(pg + 1)));
        return b;
    }

    private ViewBuilder vEmployees(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        List<Member> members = eco.employees.members(a, cid).join();
        ViewBuilder b = vb("employees", "Employés — " + c.name(), args);
        boolean manage = can(a, me, Permission.MANAGE_EMPLOYEES);
        Map<UUID, GradeManager.Hours> hours = eco.grades.hours(a, cid, clock.getAsLong()).join();
        b.m("Grades : Apprenti 30 % du métier, Employé 70 %, Confirmé 100 % (objets choisis par le patron). Heures : depuis la dernière paie · ce mois-ci.");
        for (Member m : members) {
            String ids = Long.toString(cid), pid = m.player().toString();
            boolean canSee = can(a, me, Permission.MANAGE_SALARIES) || m.player().equals(a.id());
            List<Btn> top = new ArrayList<>();
            if (canSee) top.add(ViewBuilder.nav("Historique", "salaryhist", "id", ids, "p", pid));
            if (can(a, me, Permission.MANAGE_PERMISSIONS) && m.role() != CompanyRole.OWNER) top.add(ViewBuilder.nav("Droits", "perms", "id", ids, "p", pid));
            GradeManager.Hours h = hours.get(m.player());
            String hrs = (manage || m.player().equals(a.id()))
                    ? " — " + duree(h == null ? 0 : h.periodMillis()) + " · mois " + duree(h == null ? 0 : h.monthMillis()) + (h != null && h.onDuty() ? " · en service" : "")
                    : (h != null && h.onDuty() ? " — en service" : "");
            b.line(m.name() + " — " + GradeManager.label(m.role().name(), m.grade()) + (canSee ? " — " + money(m.salary()) : "") + hrs,
                    m.role() == CompanyRole.OWNER ? "g" : (h != null && h.onDuty() ? "g" : "n"), top.toArray(new Btn[0]));
            boolean ownRow = me != null && me.role() == CompanyRole.OWNER && m.player().equals(a.id()); // le patron règle son propre salaire
            boolean manageable = a.admin() || a.isCouncil() || ownRow || (me != null && m.role() != CompanyRole.OWNER && !m.player().equals(a.id())
                    && (me.role() == CompanyRole.OWNER || (me.role() == CompanyRole.MANAGER && m.role() == CompanyRole.EMPLOYEE)));
            if (manageable) {
                List<Btn> acts = new ArrayList<>();
                if (can(a, me, Permission.MANAGE_SALARIES)) acts.add(b.act("Salaire", "emp.salary", "p", pid));
                if (manage) {
                    if (m.role() == CompanyRole.EMPLOYEE)
                        for (String gr : GradeManager.GRADES)
                            if (!gr.equals(GradeManager.normalize(m.grade()))) acts.add(b.act(gr, "emp.grade", "p", pid, "g", gr));
                    if (m.role() != CompanyRole.OWNER) acts.add(ViewBuilder.confirm(b.act("Licencier", "emp.fire", "p", pid), "Licencier " + m.name() + " ?"));
                }
                if (!acts.isEmpty()) b.m("   Actions (utilisent les champs ci-dessous)", acts.toArray(new Btn[0]));
            }
        }
        if (manage) b.field("f_player", "Citoyen à recruter (" + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + ")", "", 32);
        if (manage || can(a, me, Permission.MANAGE_SALARIES)) b.field("f_salary", "Salaire (écus par période)", "", 14);
        b.button(ViewBuilder.nav("Retour", a.admin() && me == null ? "adm_companies" : "company", "id", Long.toString(cid)));
        if (manage) b.button(b.act("Recruter", "emp.hire")).button(ViewBuilder.nav("Objets par grade", "grades", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vPerms(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        UUID pid = uuid(args, "p");
        Member me = self(a, cid);
        if (!can(a, me, Permission.MANAGE_PERMISSIONS)) throw new EconomyException("FORBIDDEN", "Permission insuffisante.");
        Member t = eco.employees.members(a, cid).join().stream().filter(m -> m.player().equals(pid)).findFirst()
                .orElseThrow(() -> new EconomyException("NOT_FOUND", "Membre introuvable."));
        ViewBuilder b = vb("perms", "Droits de " + t.name(), args);
        b.g(t.name() + " — " + roleFr(t.role()));
        for (Permission p : Permission.values()) {
            boolean on = PermissionManager.has(t, p);
            boolean locked = t.role() == CompanyRole.EMPLOYEE && p.managerOnly;
            if (locked) b.m((on ? "✔ " : "✘ ") + permFr(p) + " (réservé aux gérants)");
            else b.line((on ? "✔ " : "✘ ") + permFr(p), on ? "g" : "m", b.act(on ? "Retirer" : "Accorder", "emp.perm", "perm", p.name()));
        }
        b.button(ViewBuilder.nav("Retour", "employees", "id", Long.toString(cid)));
        if (a.admin() || (me != null && me.role() == CompanyRole.OWNER)) {
            if (t.role() == CompanyRole.EMPLOYEE) b.button(b.act("Nommer gérant", "emp.promote"));
            if (t.role() == CompanyRole.MANAGER) b.button(b.act("Retirer le gérant", "emp.demote"));
        }
        return b;
    }

    private ViewBuilder vSalaryHist(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        UUID pid = uuid(args, "p");
        ViewBuilder b = vb("salaryhist", "Historique salarial", args);
        List<SalaryChange> h = eco.employees.salaryHistory(a, cid, pid).join();
        if (h.isEmpty()) b.m("Aucun historique.");
        for (SalaryChange c : h) b.n(date(c.changedAt()) + "  " + money(c.oldSalary()) + " → " + money(c.newSalary()));
        b.button(ViewBuilder.nav("Retour", "employees", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vCompanyBank(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("cbank", "Finances — " + c.name(), args);
        b.g("Solde : " + money(eco.bank.businessBalance(a, cid).join()));
        b.h("Historique financier");
        historyLines(b, eco.bank.businessHistory(a, cid, 12, 0).join());
        b.field("f_amount", "Montant (écus)", "", 14);
        if (can(a, me, Permission.MANAGE_FINANCES)) b.field("f_target", "Payer à : " + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + " ou @Entreprise / @matricule", "", 32).field("f_desc", "Description", "", 80);
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid))).button(b.act("Apport (mon compte → caisse)", "cbank.deposit"));
        if (can(a, me, Permission.MANAGE_FINANCES)) b.button(b.act("Retrait (caisse → mon compte)", "cbank.withdraw")).button(b.act("Payer", "cbank.pay"));
        return b;
    }

    private ViewBuilder vCompanyBoard(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("cboard", "Annonces — " + c.name(), args);
        if (c.announcementsSuspended()) b.r("Les publications de cette entreprise sont suspendues par l'administration.");
        List<Announcement> list = eco.announcements.companyBoard(a, cid, LIST, 0).join();
        if (list.isEmpty()) b.m("Aucune annonce.");
        for (Announcement an : list) {
            boolean own = an.author().equals(a.id());
            boolean manageAll = can(a, me, Permission.MANAGE_ANNOUNCEMENTS);
            List<Btn> btns = new ArrayList<>();
            if ((!a.admin() || a.isCouncil()) && (own || manageAll)) {
                btns.add(b.act("Modifier", "ann.edit", "a", Long.toString(an.id())));
                btns.add(ViewBuilder.confirm(b.act("Suppr.", "ann.delete", "a", Long.toString(an.id())), "Supprimer cette annonce ?"));
            }
            b.line((an.visibility() == AnnouncementVisibility.PUBLIC ? "[Public] " : "[Interne] ") + categoryFr(an.category()) + " : " + clip(an.title(), 40)
                    + " — " + an.authorName() + " (" + date(an.createdAt()) + ")", an.visibility() == AnnouncementVisibility.PUBLIC ? "g" : "n", btns.toArray(new Btn[0]));
            b.m("   " + clip(an.body(), 90));
        }
        if (me != null) {
            b.m("Catégories : " + categoryList());
            b.field("f_title", "Titre", "", 60).field("f_body", "Description", "", 300).field("f_cat", "Catégorie", "Information", 20).field("f_days", "Expire dans (jours, facultatif)", "", 3);
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        if (me != null && can(a, me, Permission.PUBLISH_ANNOUNCEMENTS))
            b.button(b.act("Publier (public)", "ann.publish", "vis", "PUBLIC")).button(b.act("Publier (interne)", "ann.publish", "vis", "INTERNAL"));
        return b;
    }

    private ViewBuilder vBoard(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("board", "Panneau des annonces", args);
        List<Announcement> list = eco.announcements.publicBoard(null, 30, 0).join();
        if (list.isEmpty()) b.m("Aucune annonce publique pour le moment.");
        for (Announcement an : list) {
            b.g("[" + categoryFr(an.category()) + "] " + clip(an.title(), 44) + " — " + an.companyName());
            b.n("   " + clip(an.body(), 100));
            b.m("   par " + an.authorName() + " le " + date(an.createdAt()) + (an.expiresAt() != null ? " · expire le " + day(an.expiresAt()) : ""));
        }
        b.button(ViewBuilder.nav("Retour", "main")).button(ViewBuilder.nav("Mes entreprises", "companies"));
        return b;
    }

    private void invoiceLine(ViewBuilder b, Invoice i, String who, List<Btn> btns) {
        boolean open = i.status().equals("PENDING") || i.status().equals("OVERDUE");
        b.line(i.number() + "  " + who + "  " + money(i.amount()) + "  [" + statusFr(i.status()) + "]" + (i.dueAt() != null && open ? "  avant le " + day(i.dueAt()) : ""),
                i.status().equals("OVERDUE") ? "r" : open ? "n" : "m", btns.toArray(new Btn[0]));
        if (!i.description().isBlank()) b.m("   " + clip(i.description(), 90));
    }

    private ViewBuilder vInvoices(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("invoices", "Mes factures", args);
        List<Invoice> list = eco.invoices.myInvoices(a, null, 30).join();
        if (list.isEmpty()) b.m("Aucune facture.");
        for (Invoice i : list) {
            boolean open = i.status().equals("PENDING") || i.status().equals("OVERDUE");
            List<Btn> btns = new ArrayList<>();
            btns.add(ViewBuilder.nav("Voir", "invoice", "i", Long.toString(i.id())));
            if (open) {
                btns.add(ViewBuilder.confirm(b.act("Payer", "inv.pay", "i", Long.toString(i.id())), "Payer " + money(i.amount()) + " à " + i.issuerName() + " ?"));
                btns.add(b.act("Refuser", "inv.refuse", "i", Long.toString(i.id())));
            }
            invoiceLine(b, i, "de " + i.issuerName(), btns);
        }
        b.button(ViewBuilder.nav("Retour", "main"));
        return b;
    }

    /**
     * Une facture seule, affichée par le client comme le parchemin « Facture » du design system Citizen HUD.
     * Styles de lignes lus par ViewScreen : fn (numéro et date), fde (émetteur), fa (destinataire),
     * fd (description), ft (total), fs / fsr (statut, fsr = en retard).
     * La facture est cherchée dans les listes que l'acteur a déjà le droit de voir.
     */
    private ViewBuilder vInvoice(Actor a, Map<String, String> args) {
        long id = lng(args, "i");
        long cid = args.containsKey("c") ? lng(args, "c") : 0L;
        boolean emis = "emis".equals(args.get("dir"));
        List<Invoice> list = cid == 0 ? eco.invoices.myInvoices(a, null, 100).join()
                : emis ? eco.invoices.issuedByCompany(a, cid, null, 100).join()
                : eco.invoices.receivedByCompany(a, cid, null, 100).join();
        Invoice i = list.stream().filter(x -> x.id() == id).findFirst().orElse(null);
        ViewBuilder b = vb("invoice", "Facture", args);
        Btn back = cid == 0 ? ViewBuilder.nav("Retour", "invoices") : ViewBuilder.nav("Retour", "cinvoices", "id", Long.toString(cid));
        b.button(back);
        if (i == null) { b.m("Facture introuvable."); return b; }
        boolean open = i.status().equals("PENDING") || i.status().equals("OVERDUE");
        b.line("N° " + i.number() + " · " + day(i.issuedAt()), "fn");
        b.line(i.issuerName(), "fde");
        b.line(i.recipientName() + (i.recipientType().equals("PLAYER") ? hibouTag(i.recipientId()) : ""), "fa");
        if (!i.description().isBlank()) b.line(i.description(), "fd");
        b.line(money(i.amount()), "ft");
        b.line(statusFr(i.status()) + (i.dueAt() != null && open ? " · à payer avant le " + day(i.dueAt()) : ""),
                i.status().equals("OVERDUE") ? "fsr" : "fs");
        String ids = Long.toString(i.id());
        if (open && cid == 0) {
            b.button(b.act("Refuser", "inv.refuse", "i", ids));
            b.button(ViewBuilder.confirm(b.act("Payer " + money(i.amount()), "inv.pay", "i", ids), "Payer " + money(i.amount()) + " à " + i.issuerName() + " ?"));
        } else if (open && !emis) {
            Member me = self(a, cid);
            if (me != null && can(a, me, Permission.MANAGE_FINANCES)) {
                b.button(b.act("Refuser", "inv.refuse", "i", ids));
                b.button(ViewBuilder.confirm(b.act("Payer " + money(i.amount()), "inv.pay", "i", ids), "Payer " + money(i.amount()) + " depuis la caisse ?"));
            }
        } else if (open) {
            Member me = self(a, cid);
            if (me != null && can(a, me, Permission.ISSUE_INVOICES))
                b.button(ViewBuilder.confirm(b.act("Annuler la facture", "inv.cancel", "i", ids), "Annuler cette facture ?"));
        }
        return b;
    }

    private ViewBuilder vCompanyInvoices(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("cinvoices", "Factures — " + c.name(), args);
        b.h("Émises");
        List<Invoice> issued = eco.invoices.issuedByCompany(a, cid, null, 15).join();
        if (issued.isEmpty()) b.m("Aucune facture émise.");
        for (Invoice i : issued) {
            boolean open = i.status().equals("PENDING") || i.status().equals("OVERDUE");
            List<Btn> btns = new ArrayList<>();
            btns.add(ViewBuilder.nav("Voir", "invoice", "i", Long.toString(i.id()), "c", Long.toString(cid), "dir", "emis"));
            if (open && me != null && can(a, me, Permission.ISSUE_INVOICES)) btns.add(ViewBuilder.confirm(b.act("Annuler", "inv.cancel", "i", Long.toString(i.id())), "Annuler cette facture ?"));
            invoiceLine(b, i, "à " + i.recipientName() + (i.recipientType().equals("PLAYER") ? hibouTag(i.recipientId()) : ""), btns);
        }
        if (can(a, me, Permission.VIEW_FINANCES)) {
            b.h("Reçues");
            List<Invoice> recv = eco.invoices.receivedByCompany(a, cid, null, 15).join();
            if (recv.isEmpty()) b.m("Aucune facture reçue.");
            for (Invoice i : recv) {
                boolean open = i.status().equals("PENDING") || i.status().equals("OVERDUE");
                List<Btn> btns = new ArrayList<>();
                btns.add(ViewBuilder.nav("Voir", "invoice", "i", Long.toString(i.id()), "c", Long.toString(cid), "dir", "recu"));
                if (open && me != null && can(a, me, Permission.MANAGE_FINANCES)) {
                    btns.add(ViewBuilder.confirm(b.act("Payer", "inv.pay", "i", Long.toString(i.id())), "Payer " + money(i.amount()) + " depuis la caisse ?"));
                    btns.add(b.act("Refuser", "inv.refuse", "i", Long.toString(i.id())));
                }
                invoiceLine(b, i, "de " + i.issuerName(), btns);
            }
        }
        boolean issue = me != null && can(a, me, Permission.ISSUE_INVOICES);
        if (issue) b.field("f_target", hibou.available() ? "Destinataire : n° de hibou ou nom RP (joueur), nom / matricule (entreprise)" : "Destinataire : nom RP (joueur), nom ou matricule (entreprise)", "", 32).field("f_desc", "Description", "", 120)
                .field("f_amount", "Montant (écus)", "", 14).field("f_due", "Échéance en jours (facultatif)", "", 3);
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        if (issue) b.button(b.act(hibou.available() ? "Facturer un joueur (n° hibou)" : "Facturer un joueur", "inv.create", "kind", "player")).button(b.act("Facturer une entreprise", "inv.create", "kind", "company"));
        return b;
    }

    private void taxLines(ViewBuilder b, List<TaxDeclaration> list, boolean payable) {
        if (list.isEmpty()) b.m("Aucune déclaration.");
        for (TaxDeclaration d : list) {
            List<Btn> btns = new ArrayList<>();
            if (payable && d.status().equals("DUE")) btns.add(ViewBuilder.confirm(b.act("Payer", "tax.pay", "d", Long.toString(d.id())), "Payer " + money(d.amount()) + " d'impôt ?"));
            b.line(day(d.periodStart()) + " → " + day(d.periodEnd()) + "  " + taxFr(d.kind()) + "  base " + money(d.baseAmount()) + " × " + pct(d.rateBp())
                    + " = " + money(d.amount()) + "  [" + statusFr(d.status()) + "]", d.status().equals("DUE") ? "r" : "n", btns.toArray(new Btn[0]));
        }
    }

    private ViewBuilder vTax(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("tax", "Mes impôts", args);
        b.h("Taux en vigueur");
        List<TaxRate> rates = eco.tax.publicRates().join();
        if (rates.isEmpty()) b.m("Aucune taxe configurée.");
        for (TaxRate r : rates) b.n(taxFr(r.kind()) + " : " + (r.enabled() ? pct(r.rateBp()) + (r.mode() == TaxMode.AUTO ? " (prélèvement automatique)" : " (déclaration)") : "désactivée"));
        b.h("Mes déclarations");
        taxLines(b, eco.tax.myDeclarations(a, LIST).join(), true);
        b.button(ViewBuilder.nav("Retour", "main"));
        return b;
    }

    private ViewBuilder vCompanyTax(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        ViewBuilder b = vb("ctax", "Impôts — " + c.name(), args);
        taxLines(b, eco.tax.companyDeclarations(a, cid, LIST).join(), self(a, cid) != null);
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vNotifs(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("notifs", "Notifications", args);
        List<NotificationManager.Notif> list = eco.notifications.history(a.id(), 30, 0).join();
        if (list.isEmpty()) b.m("Aucune notification.");
        for (NotificationManager.Notif n : list) b.line(date(n.createdAt()) + "  " + clip(n.message(), 110), n.read() ? "m" : "n");
        b.button(ViewBuilder.nav("Retour", "main")).button(b.act("Tout marquer comme lu", "notif.readall"));
        return b;
    }

    // ================================================================== recensement

    private ViewBuilder vCensus(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("census", "Recensement du royaume", args);
        Optional<CensusManager.Entry> cur = eco.census.get(a.id()).join();
        CensusManager.Entry e = cur.orElse(null);
        String auto = eco.census.autoProfession(a.id()).join();
        String prof = e != null && !e.profession().isEmpty() ? e.profession() + " (fixée par l'administration)" : auto + " (selon votre entreprise)";
        b.h("Fiche de citoyen");
        b.n("Prénom : " + (e == null || e.firstName().isEmpty() ? "à remplir" : e.firstName()));
        b.n("Nom : " + (e == null || e.lastName().isEmpty() ? "à remplir" : e.lastName()));
        b.n("Âge : " + (e == null || e.age() <= 0 ? "à remplir" : e.age() + " ans"));
        b.n("Profession : " + prof);
        b.blank();
        boolean done = e != null && e.validated();
        if (done) {
            b.g("Recensement validé. Ces informations remplacent votre pseudo dans la liste des joueurs (Tab).");
            b.m("Une erreur sur votre fiche ? Adressez-vous au Conseil du royaume.");
        } else {
            if (e == null) b.r("Vous n'êtes pas encore recensé : remplissez votre demande, le Conseil du royaume la validera.");
            else b.m("Demande envoyée : elle attend la validation du Conseil du royaume. Vous pouvez encore la corriger.");
            b.field("f_first", "Prénom", e == null ? "" : e.firstName(), CensusManager.MAX_NAME)
                    .field("f_last", "Nom de famille", e == null ? "" : e.lastName(), CensusManager.MAX_NAME)
                    .field("f_age", "Âge", e == null || e.age() <= 0 ? "" : Integer.toString(e.age()), 3);
        }
        b.button(ViewBuilder.nav("Retour", "main"));
        if (!done) b.button(b.act(e == null ? "Envoyer ma demande" : "Mettre à jour ma demande", "census.request"));
        if (eco.census.canCensus(a).join()) b.button(ViewBuilder.nav("Recensement des citoyens", "adm_census"));
        return b;
    }

    private ViewBuilder vAdmCensus(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_census", "Recensement des citoyens", args);
        List<CensusManager.Row> rows = eco.census.list(a, 150).join();
        long done = rows.stream().filter(r -> r.entry() != null && r.entry().validated()).count();
        long open = rows.stream().filter(r -> r.entry() != null && !r.entry().validated()).count();
        b.g("Recensés (validés) : " + done + " · demandes en attente : " + open + " · non recensés : " + (rows.size() - done - open));
        if (open > 0) b.m("Les demandes en attente sont en haut de la liste : ouvrez la fiche pour la valider ou la refuser.");
        if (rows.isEmpty()) b.m("Aucun joueur connu.");
        for (CensusManager.Row r : rows) {
            CensusManager.Entry e = r.entry();
            Btn open1 = ViewBuilder.nav("Fiche", "adm_census_p", "p", r.player().toString());
            if (e == null) { b.m(r.playerName() + " — non recensé", open1); continue; }
            String txt = r.playerName() + " → " + (e.firstName() + " " + e.lastName()).trim() + ", " + (e.age() > 0 ? e.age() + " ans" : "âge ?")
                    + (e.profession().isEmpty() ? "" : ", " + e.profession());
            b.line(txt + (e.validated() ? "" : "  (demande en attente)"), e.validated() ? "n" : "r", open1);
        }
        b.button(ViewBuilder.nav("Retour", a.admin() ? "admin" : "main"));
        return b;
    }

    private ViewBuilder vAdmCensusPlayer(Actor a, Map<String, String> args) {
        UUID pid = uuid(args, "p");
        String pname = eco.players.findByUuid(pid).join().map(PlayerManager.PlayerRef::name).orElse(pid.toString());
        ViewBuilder b = vb("adm_census_p", "Recensement — " + pname, args);
        CensusManager.Entry e = eco.census.get(pid).join().orElse(null);
        String auto = eco.census.autoProfession(pid).join();
        b.h("Pseudo Minecraft : " + pname);
        if (e == null) b.r("Ce joueur n'est pas encore recensé : remplissez sa fiche, enregistrez, puis validez.");
        else {
            b.n("Prénom : " + e.firstName() + " · Nom : " + e.lastName() + " · Âge : " + (e.age() > 0 ? e.age() + " ans" : "?"));
            b.n("Profession affichée : " + (e.profession().isEmpty() ? auto + " (automatique)" : e.profession() + " (fixée)"));
            if (e.validated()) b.g("Fiche validée (" + date(e.updatedAt()) + ")."); else b.r("Demande en attente de validation (" + date(e.updatedAt()) + ").");
        }
        b.m("Profession automatique (entreprise) : " + auto + ". Laissez le champ Profession vide pour la garder.");
        b.field("f_first", "Prénom", e == null ? "" : e.firstName(), CensusManager.MAX_NAME)
                .field("f_last", "Nom de famille", e == null ? "" : e.lastName(), CensusManager.MAX_NAME)
                .field("f_age", "Âge", e == null || e.age() <= 0 ? "" : Integer.toString(e.age()), 3)
                .field("f_prof", "Profession (vide = automatique)", e == null ? "" : e.profession(), CensusManager.MAX_PROFESSION);
        if (e != null && !e.validated()) b.field("f_motif", "Motif en cas de refus (facultatif)", "", 120);
        b.button(ViewBuilder.nav("Retour", "adm_census")).button(b.act("Enregistrer", "adm.census.save"));
        if (e != null) {
            if (e.validated()) b.button(b.act("Rouvrir au joueur", "adm.census.unlock"));
            else {
                if (e.complete()) b.button(b.act("Valider", "adm.census.validate"));
                b.button(ViewBuilder.confirm(b.act("Refuser", "adm.census.reject"), "Refuser la demande de recensement de " + pname + " ?"));
            }
            b.button(ViewBuilder.confirm(b.act("Effacer", "adm.census.delete"), "Effacer le recensement de " + pname + " ?"));
        }
        return b;
    }

    // ================================================================== ecrans administrateur

    private ViewBuilder vAdmin(Actor a, String id, Map<String, String> args) {
        requireAdmin(a);
        return switch (id) {
            case "admin" -> vDashboard(a, args);
            case "treasury" -> vTreasury(a, args);
            case "adm_companies" -> vAdmCompanies(a, args);
            case "adm_requests" -> vAdmRequests(a, args);
            case "adm_reqinfo" -> vAdmReqInfo(a, args);
            case "adm_players" -> vAdmPlayers(a, args);
            case "adm_members" -> vAdmMembers(a, args);
            case "adm_tax" -> vAdmTax(a, args);
            case "adm_tx" -> vAdmTx(a, args);
            case "adm_taxhist" -> vAdmTaxHist(a, args);
            case "adm_ann" -> vAdmAnn(a, args);
            case "adm_audit" -> vAdmAudit(a, args);
            case "adm_settings" -> vAdmSettings(a, args);
            case "adm_limits" -> vAdmLimits(a, args);
            case "adm_staff" -> vAdmStaff(a, args);
            default -> throw new EconomyException("BAD_VIEW", "Écran inconnu.");
        };
    }

    private ViewBuilder vDashboard(Actor a, Map<String, String> args) {
        AdminManager.Dashboard d = eco.admin.dashboard(a).join();
        ViewBuilder b = vb("admin", "Administration du royaume", args);
        b.h("Tableau de bord");
        b.g("Trésor royal : " + money(d.treasury()));
        Map<String, Long> s = d.companiesByStatus();
        b.n("Entreprises : " + s.get("ACTIVE") + " actives · " + s.get("SUSPENDED") + " suspendues · " + s.get("CLOSED") + " fermées");
        if (d.pendingRequests() > 0) b.r("Demandes de création en attente : " + d.pendingRequests()); else b.m("Aucune demande en attente.");
        b.n("Joueurs connus : " + d.players());
        b.n("Argent en circulation : comptes personnels " + money(d.personalTotal()) + " · comptes professionnels " + money(d.businessTotal()));
        b.n("Factures ouvertes : " + d.openInvoices() + " · Annonces actives : " + d.activeAnnouncements());
        b.button(ViewBuilder.nav("Retour", "main")).button(ViewBuilder.nav("Entreprises", "adm_companies")).button(ViewBuilder.nav("Demandes", "adm_requests"))
                .button(ViewBuilder.nav("Joueurs", "adm_players")).button(ViewBuilder.nav("Recensement", "adm_census")).button(ViewBuilder.nav("Personnel du royaume", "adm_staff")).button(ViewBuilder.nav("Propriétaires", "adm_members", "role", "OWNER"))
                .button(ViewBuilder.nav("Gérants", "adm_members", "role", "MANAGER")).button(ViewBuilder.nav("Employés", "adm_members", "role", "EMPLOYEE"))
                .button(ViewBuilder.nav("Taxes", "adm_tax")).button(ViewBuilder.nav("Trésorerie", "treasury")).button(ViewBuilder.nav("Hist. bancaire", "adm_tx"))
                .button(ViewBuilder.nav("Hist. fiscal", "adm_taxhist")).button(ViewBuilder.nav("Annonces", "adm_ann"))
                .button(ViewBuilder.nav("Suspension", "adm_companies", "mode", "suspend")).button(ViewBuilder.nav("Fermeture", "adm_companies", "mode", "close"))
                .button(ViewBuilder.nav("Journal", "adm_audit")).button(ViewBuilder.nav("Paramètres", "adm_settings"));
        return b;
    }

    private static String txLabel(String type) {
        return switch (type) {
            case "TAX" -> "Taxes"; case "ROYAL_EXPENSE" -> "Dépenses royales"; case "ROYAL_REVENUE" -> "Revenus administratifs";
            case "DEPOSIT" -> "Dépôt"; case "WITHDRAWAL" -> "Retrait"; case "TRANSFER" -> "Virement"; case "SALARY" -> "Salaire";
            case "INVOICE_PAYMENT" -> "Facture"; default -> type;
        };
    }

    private ViewBuilder vTreasury(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("treasury", "Trésorerie royale", args);
        b.g("Solde royal : " + money(eco.treasury.balance(a).join()));
        long now = clock.getAsLong();
        b.h("Entrées et sorties (30 derniers jours)");
        List<TreasuryStat> stats = eco.treasury.stats(a, now - 30 * DAY, now + 1).join();
        long in = 0, out = 0;
        if (stats.isEmpty()) b.m("Aucun mouvement.");
        for (TreasuryStat st : stats) { in += st.in(); out += st.out(); b.n(txLabel(st.type().name()) + " : entrées " + money(st.in()) + " · sorties " + money(st.out())); }
        b.g("Total : entrées " + money(in) + " · sorties " + money(out));
        b.h("Historique");
        historyLines(b, eco.treasury.history(a, 10, 0).join());
        b.field("f_amount", "Montant (écus)", "", 14).field("f_target", "Bénéficiaire : " + (hibou.available() ? "nom RP ou n° de hibou" : "nom RP") + " ou @Entreprise / @matricule", "", 32).field("f_reason", "Motif (obligatoire)", "", 120);
        b.button(ViewBuilder.nav("Retour", "admin")).button(ViewBuilder.confirm(b.act("Verser au bénéficiaire", "adm.spend", "to", "target"), "Effectuer cette dépense royale ?"))
                .button(ViewBuilder.confirm(b.act("Retirer en espèces", "adm.spend", "to", "cash"), "Retirer ces fonds en pièces ?")).button(b.act("Revenu en espèces", "adm.revenue"));
        return b;
    }

    private Map<Long, String> companyNames(Actor a) {
        Map<Long, String> m = new HashMap<>();
        for (Company c : eco.companies.listAll(a).join()) m.put(c.id(), c.name());
        return m;
    }

    private ViewBuilder vAdmCompanies(Actor a, Map<String, String> args) {
        String mode = args.getOrDefault("mode", "all");
        ViewBuilder b = vb("adm_companies", switch (mode) { case "suspend" -> "Suspension des entreprises"; case "close" -> "Fermeture des entreprises"; default -> "Gestion des entreprises"; }, args);
        List<Company> list = eco.companies.listAll(a).join();
        int shown = 0;
        for (Company c : list) {
            if (shown++ >= 40) { b.m("… liste tronquée à 40 entreprises."); break; }
            String bal = c.status() == CompanyStatus.CLOSED ? "" : " · caisse " + money(eco.bank.businessBalance(a, c.id()).join());
            String ids = Long.toString(c.id());
            List<Btn> btns = new ArrayList<>();
            switch (mode) {
                case "suspend" -> {
                    if (c.status() == CompanyStatus.ACTIVE) btns.add(ViewBuilder.confirm(b.act("Suspendre", "adm.co.suspend", "id", ids), "Suspendre « " + c.name() + " » ?"));
                    if (c.status() == CompanyStatus.SUSPENDED) btns.add(b.act("Réactiver", "adm.co.activate", "id", ids));
                }
                case "close" -> {
                    if (c.status() == CompanyStatus.ACTIVE || c.status() == CompanyStatus.SUSPENDED)
                        btns.add(ViewBuilder.confirm(b.act("Fermer", "adm.co.close", "id", ids), "Fermer définitivement « " + c.name() + " » ? Cette action est irréversible."));
                }
                default -> {
                    if (c.status() != CompanyStatus.CLOSED) btns.add(ViewBuilder.nav("Membres", "employees", "id", ids));
                    btns.add(b.act("Emblème", "adm.co.emblem", "id", ids));
                }
            }
            b.line(c.matricule() + " " + c.name() + " [" + statusFr(c.status().name()) + "] " + c.sector() + bal + (mode.equals("all") ? " · emblème : " + Emblems.label(c.emblem()) : ""), c.status() == CompanyStatus.ACTIVE ? "n" : "r", btns.toArray(new Btn[0]));
        }
        if (list.isEmpty()) b.m("Aucune entreprise.");
        if (!mode.equals("all")) b.field("f_reason", "Motif (obligatoire)", "", 120);
        else {
            b.m("Emblème = code à 3 lettres lu par Citizen Métiers : " + Emblems.keys() + ". CON = concessionnaire (Create, Aeronautics, Immersive Aircraft). LIB = librairie (enchantements, affiches vierges, livres). HOP = médecins de l'hôpital (Citizen Médical). BAN et AUC = aucune restriction ; vide = détection d'après le secteur.");
            b.field("f_emblem", "Nouvel emblème (puis bouton « Emblème » de l'entreprise)", "", 40);
        }
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmStaff(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_staff", "Personnel du royaume", args);
        List<RoyalStaffManager.Staff> list = eco.staff.list(a).join();
        b.g("Employés de la couronne : " + list.size() + " · salaires versés par la trésorerie royale à chaque période de paie");
        b.m("Seuls les employés de la couronne (et les admins) peuvent réaliser le recensement : /recensement. « Modifier » utilise les champs du bas (vide = inchangé).");
        if (list.isEmpty()) b.m("Aucun employé pour le moment.");
        for (RoyalStaffManager.Staff s : list) {
            String pid = s.player().toString();
            b.line(s.name() + " — " + s.title() + " — " + money(s.salary()), "n",
                    b.act("Modifier", "adm.staff.set", "p", pid),
                    ViewBuilder.confirm(b.act("Renvoyer", "adm.staff.fire", "p", pid), "Renvoyer " + s.name() + " de la couronne ?"));
        }
        b.field("f_player", "Citoyen (nom RP ou n° de hibou)", "", 32).field("f_title", "Titre (ex. Greffier, Scribe)", "", RoyalStaffManager.MAX_TITLE)
                .field("f_salary", "Salaire (écus par période)", "", 14);
        b.button(ViewBuilder.nav("Retour", "admin")).button(b.act("Recruter", "adm.staff.hire"));
        return b;
    }

    private ViewBuilder vAdmRequests(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_requests", "Demandes de création", args);
        List<CompanyRequest> list = eco.companies.pendingRequests(a).join();
        if (list.isEmpty()) b.m("Aucune demande en attente.");
        for (CompanyRequest r : list) {
            String id = Long.toString(r.id());
            b.line("#" + r.id() + " « " + r.name() + " » — " + r.sector() + " — par " + r.applicantName() + " (" + date(r.createdAt()) + ")", "g",
                    ViewBuilder.nav("Infos", "adm_reqinfo", "r", id));
            b.m("   " + clip(r.description(), 100));
            b.m("   Décision :", ViewBuilder.confirm(b.act("Accepter", "adm.req.accept", "r", id), "Accepter « " + r.name() + " » ?"),
                    b.act("Refuser", "adm.req.refuse", "r", id), b.act("Modifs", "adm.req.changes", "r", id));
        }
        b.field("f_note", "Note / motif (obligatoire pour refuser ou demander des modifications)", "", 200);
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmReqInfo(Actor a, Map<String, String> args) {
        long rid = lng(args, "r");
        ApplicantInfo info = eco.companies.applicantInfo(a, rid).join();
        ViewBuilder b = vb("adm_reqinfo", "Informations sur le demandeur", args);
        b.g(info.name());
        b.m("UUID : " + info.uuid());
        b.n("Première connexion : " + date(info.firstSeen()) + " · dernière : " + date(info.lastSeen()));
        b.n("Entreprises actives : " + info.activeCompanies() + " · demandes refusées : " + info.refusedRequests());
        eco.companies.pendingRequests(a).join().stream().filter(r -> r.id() == rid).findFirst().ifPresent(r -> {
            b.h("Demande");
            b.n("Nom : " + r.name() + " · Secteur : " + r.sector());
            b.n("Description : " + clip(r.description(), 200));
            if (r.emblem() != null && !r.emblem().isBlank()) b.n("Emblème : " + r.emblem());
        });
        b.button(ViewBuilder.nav("Retour", "adm_requests"));
        return b;
    }

    private ViewBuilder vAdmPlayers(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_players", "Gestion des joueurs", args);
        List<PlayerManager.PlayerRow> list = eco.players.list(a, 60, 0).join();
        if (list.isEmpty()) b.m("Aucun joueur enregistré.");
        for (PlayerManager.PlayerRow p : list) b.n(p.name() + " — solde " + money(p.balance()) + " — vu le " + date(p.lastSeen()));
        b.m("Les exonérations fiscales se gèrent dans le menu Taxes ; les entreprises dans Propriétaires, Gérants et Employés.");
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmMembers(Actor a, Map<String, String> args) {
        CompanyRole role;
        try { role = CompanyRole.valueOf(args.getOrDefault("role", "EMPLOYEE")); } catch (IllegalArgumentException e) { throw new EconomyException("BAD_ARG", "Rôle invalide."); }
        ViewBuilder b = vb("adm_members", switch (role) { case OWNER -> "Gestion des propriétaires"; case MANAGER -> "Gestion des gérants"; case EMPLOYEE -> "Gestion des employés"; }, args);
        List<AdminManager.AdminMember> list = eco.admin.members(a, role, 60).join();
        if (list.isEmpty()) b.m("Aucun membre.");
        for (AdminManager.AdminMember am : list) {
            Member m = am.member();
            List<Btn> btns = new ArrayList<>();
            String cid = Long.toString(m.companyId()), pid = m.player().toString();
            switch (role) {
                case OWNER -> btns.add(b.act("Transférer", "adm.owner.transfer", "id", cid));
                case MANAGER -> btns.add(ViewBuilder.confirm(b.act("Retirer", "adm.emp.demote", "id", cid), "Retirer le gérant " + m.name() + " ?"));
                case EMPLOYEE -> btns.add(ViewBuilder.confirm(b.act("Licencier", "adm.emp.fire", "id", cid, "p", pid), "Licencier " + m.name() + " ?"));
            }
            b.line(m.name() + " — " + am.companyName() + " · " + m.grade() + " · " + money(m.salary()), "n", btns.toArray(new Btn[0]));
        }
        if (role == CompanyRole.OWNER) b.field("f_player", "Nouveau propriétaire (nom RP, déjà membre)", "", 32).field("f_reason", "Motif", "", 120);
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmTax(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_tax", "Configuration des taxes", args);
        Map<TaxKind, TaxRate> latest = new EnumMap<>(TaxKind.class);
        for (TaxRate r : eco.tax.latestRates(a).join()) latest.put(r.kind(), r);
        long now = clock.getAsLong();
        b.h("Taxes (un changement prend effet à la prochaine période)");
        for (TaxKind k : TaxKind.values()) {
            TaxRate r = latest.get(k);
            String text = taxFr(k) + " : " + (r == null ? "non configurée" : (r.enabled() ? pct(r.rateBp()) : "désactivée") + " · "
                    + (r.mode() == TaxMode.AUTO ? "automatique" : "déclaration") + " · base " + (switch (r.base()) { case REVENUE -> "chiffre d'affaires"; case PROFIT -> "bénéfice"; case SELECTED_INCOME -> "revenus choisis"; case SALARY -> "salaires"; })
                    + (r.effectiveFrom() > now ? " · effet le " + day(r.effectiveFrom()) : ""));
            List<Btn> btns = new ArrayList<>(List.of(b.act("Taux", "adm.tax.rate", "kind", k.name()), b.act(r != null && r.enabled() ? "Désactiver" : "Activer", "adm.tax.toggle", "kind", k.name()),
                    b.act("Mode", "adm.tax.mode", "kind", k.name())));
            if (k == TaxKind.BUSINESS_INCOME) btns.add(b.act("Base", "adm.tax.base", "kind", k.name()));
            b.line(text, r != null && r.enabled() ? "g" : "m", btns.toArray(new Btn[0]));
        }
        b.n("Fréquence : " + periodText(eco.tax.periodMinutes().join()), b.act("Appliquer", "adm.tax.period"));
        Set<TxType> types = eco.tax.personalIncomeTypes().join();
        b.h("Revenus personnels imposables");
        for (TxType t : TaxManager.SELECTABLE_PERSONAL_TYPES) {
            String l = switch (t) { case SALARY -> "Salaires reçus"; case ROYAL_EXPENSE -> "Versements royaux reçus"; default -> "Virements reçus (déconseillé)"; };
            b.line((types.contains(t) ? "✔ " : "✘ ") + l, types.contains(t) ? "g" : "m", b.act("Basculer", "adm.tax.ptype", "type", t.name()));
        }
        b.h("Exonérations actives");
        List<TaxManager.Exemption> ex = eco.tax.exemptions(a).join();
        if (ex.isEmpty()) b.m("Aucune.");
        for (TaxManager.Exemption e : ex) b.n((e.subjectType().equals("PLAYER") ? "Joueur " : "Entreprise ") + e.subjectName() + " — " + taxFr(e.kind()));
        b.field("f_rate", "Taux en % (ex : 10 ou 12,5)", "", 8).field("f_period", "Fréquence en minutes (10080 = hebdomadaire)", "", 8).field("f_subject", "Exonération : nom RP, nom ou matricule d'entreprise", "", 32);
        b.button(ViewBuilder.nav("Retour", "admin")).button(b.act("Exonérer joueur", "adm.tax.exempt", "who", "player")).button(b.act("Exonérer entreprise", "adm.tax.exempt", "who", "company"))
                .button(b.act("Lever exo. joueur", "adm.tax.unexempt", "who", "player")).button(b.act("Lever exo. entreprise", "adm.tax.unexempt", "who", "company"));
        return b;
    }

    private ViewBuilder vAdmTx(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_tx", "Historique bancaire", args);
        List<AdminManager.TxRow> list = eco.admin.transactions(a, 30, 0).join();
        if (list.isEmpty()) b.m("Aucune transaction.");
        for (AdminManager.TxRow t : list) b.n("#" + t.id() + " " + date(t.createdAt()) + " " + txLabel(t.type()) + " " + money(t.amount()) + " : " + clip(t.source(), 16) + " → " + clip(t.target(), 16));
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmTaxHist(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_taxhist", "Historique fiscal", args);
        Map<Long, String> cn = companyNames(a);
        Map<String, String> pn = new HashMap<>();
        for (PlayerManager.PlayerRow p : eco.players.list(a, 100, 0).join()) pn.put(p.uuid().toString(), p.name());
        List<TaxDeclaration> list = eco.tax.allDeclarations(a, null, 30, 0).join();
        if (list.isEmpty()) b.m("Aucune déclaration.");
        for (TaxDeclaration d : list) {
            String who = d.accountType() == AccountType.BUSINESS ? cn.getOrDefault(Long.parseLong(d.accountId()), "?") : pn.getOrDefault(d.accountId(), "?");
            List<Btn> btns = new ArrayList<>();
            if (d.status().equals("DUE")) btns.add(ViewBuilder.confirm(b.act("Lever", "adm.tax.waive", "d", Long.toString(d.id())), "Exonérer cette déclaration ?"));
            b.line("#" + d.id() + " " + who + " · " + taxFr(d.kind()) + " · base " + money(d.baseAmount()) + " × " + pct(d.rateBp()) + " = " + money(d.amount()) + " [" + statusFr(d.status()) + "]",
                    d.status().equals("DUE") ? "r" : "n", btns.toArray(new Btn[0]));
        }
        b.field("f_reason", "Motif (pour lever une déclaration)", "", 120);
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmAnn(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_ann", "Gestion des annonces", args);
        Map<Long, Company> companies = new HashMap<>();
        for (Company c : eco.companies.listAll(a).join()) companies.put(c.id(), c);
        List<Announcement> list = eco.announcements.adminList(a, null, 30, 0).join();
        if (list.isEmpty()) b.m("Aucune annonce.");
        for (Announcement an : list) {
            Company c = companies.get(an.companyId());
            List<Btn> btns = new ArrayList<>();
            if (an.status().equals("ACTIVE")) btns.add(ViewBuilder.confirm(b.act("Retirer", "adm.ann.remove", "a", Long.toString(an.id())), "Retirer cette annonce ?"));
            if (c != null) btns.add(b.act(c.announcementsSuspended() ? "Autoriser pub." : "Suspendre pub.", "adm.ann.pub", "id", Long.toString(c.id()), "on", c.announcementsSuspended() ? "0" : "1"));
            b.line("#" + an.id() + " [" + statusFr(an.status()) + "][" + (an.visibility() == AnnouncementVisibility.PUBLIC ? "Pub" : "Int") + "] " + clip(an.title(), 32) + " — " + an.companyName() + " (" + an.authorName() + ")",
                    an.status().equals("ACTIVE") ? "n" : "m", btns.toArray(new Btn[0]));
        }
        b.field("f_reason", "Motif (obligatoire)", "", 120);
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmAudit(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_audit", "Journal administratif", args);
        List<AdminManager.AuditRow> list = eco.admin.audit(a, 40, 0).join();
        if (list.isEmpty()) b.m("Journal vide.");
        for (AdminManager.AuditRow r : list) b.n(date(r.createdAt()) + " " + r.actor() + " · " + r.action() + " " + clip(r.target(), 18) + " " + clip(r.details(), 60));
        b.button(ViewBuilder.nav("Retour", "admin"));
        return b;
    }

    private ViewBuilder vAdmSettings(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("adm_settings", "Paramètres généraux", args);
        String zoneId = eco.admin.timeZone().join();
        b.n("Fuseau horaire (périodes fiscales, affichage) : " + zoneId);
        b.n("Fréquence des taxes : " + periodText(eco.tax.periodMinutes().join()) + " (menu Taxes)");
        b.m("Les salaires sont versés une fois par période fiscale hebdomadaire ; une paie ne peut jamais être versée deux fois.");
        b.m("Sauvegardes automatiques de la base : dossier citizeneconomy/backups du monde.");
        b.field("f_zone", "Fuseau horaire (ex : Europe/Paris)", zoneId, 40).field("f_backup", "Sauvegarde automatique toutes les N minutes", "", 6);
        b.button(ViewBuilder.nav("Retour", "admin")).button(b.act("Appliquer le fuseau", "adm.zone")).button(b.act("Appliquer sauvegarde", "adm.backup.interval"))
                .button(b.act("Sauvegarder maintenant", "adm.backup.now")).button(b.act("Vérifier les soldes", "adm.verify")).button(ViewBuilder.nav("Limites d'annonces", "adm_limits"));
        return b;
    }

    private ViewBuilder vAdmLimits(Actor a, Map<String, String> args) {
        AnnouncementManager.Limits l = eco.announcements.limits().join();
        ViewBuilder b = vb("adm_limits", "Limites des annonces", args);
        b.m("Modifiables à chaud, sans redémarrage.");
        b.field("f_l_title", "Longueur max du titre (10-100)", Integer.toString(l.maxTitle()), 4).field("f_l_body", "Longueur max de la description (50-2000)", Integer.toString(l.maxBody()), 5)
                .field("f_l_hour", "Annonces max par heure et par joueur (1-60)", Integer.toString(l.perHour()), 3).field("f_l_cool", "Délai entre deux annonces, secondes (0-600)", Integer.toString(l.cooldownSeconds()), 4)
                .field("f_l_active", "Annonces actives max par entreprise (1-500)", Integer.toString(l.maxActivePerCompany()), 4);
        b.button(ViewBuilder.nav("Retour", "adm_settings")).button(b.act("Enregistrer", "adm.limits"));
        return b;
    }

    // ================================================================== caisse, stock, comptabilite

    private final Map<String, Map<Long, Long>> carts = new ConcurrentHashMap<>();

    private Map<Long, Long> cart(Actor a, long cid) {
        if (carts.size() > 500) carts.clear(); // garde-fou memoire : un panier perdu se refait en quelques secondes
        return carts.computeIfAbsent(a.id() + ":" + cid, k -> Collections.synchronizedMap(new LinkedHashMap<>()));
    }

    private static boolean canRead(Actor a, Member me) {
        return can(a, me, Permission.CASHIER) || can(a, me, Permission.MANAGE_STOCK) || can(a, me, Permission.VIEW_ACCOUNTING);
    }

    /** « 25 », « 12,5 » ou « 25 % » -> points de base ; vide = -1 (prix fixe). */
    private static long marginBp(String s) {
        String t = s == null ? "" : s.replace("%", "").replace(',', '.').replaceAll("[\\s\\u00a0]", "");
        if (t.isEmpty()) return -1;
        if (!t.matches("\\d{1,5}(\\.\\d{1,2})?")) throw new EconomyException("BAD_ARG", "Marge : un pourcentage est attendu (ex : 25 ou 12,5).");
        return Math.round(Double.parseDouble(t) * 100);
    }

    /** Pourcentage obligatoire (vide = erreur) -> points de base. */
    private static int pctBp(String s) {
        long bp = marginBp(s);
        if (bp < 0) throw new EconomyException("BAD_ARG", "Un pourcentage est attendu (ex : 0,1 ou 20).");
        return (int) bp;
    }

    private static String marginText(long bp) { return bp < 0 ? "" : pct((int) bp).replace(" %", "").replace(",00", ""); }

    private static long qty(String s, String name, boolean allowZero) {
        String t = s == null ? "" : s.trim();
        if (t.isEmpty() && allowZero) return 0;
        if (!t.matches("\\d{1,7}")) throw new EconomyException("BAD_ARG", name + " : nombre entier attendu.");
        long v = Long.parseLong(t);
        if (v == 0 && !allowZero) throw new EconomyException("BAD_ARG", name + " : doit être supérieur à 0.");
        return v;
    }

    private ViewBuilder vPos(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("pos", "Caisse — " + c.name(), args);
        if (!can(a, me, Permission.CASHIER)) b.r("Vous n'avez pas le droit de tenir la caisse (lecture seule).");
        List<StockManager.Product> products = eco.stock.list(a, cid, false).join();
        Map<Long, StockManager.Product> byId = new HashMap<>();
        for (StockManager.Product p : products) byId.put(p.id(), p);
        Map<Long, Long> cart = cart(a, cid);
        long total = 0;
        b.h("Panier");
        List<Map.Entry<Long, Long>> entries;
        synchronized (cart) { entries = new ArrayList<>(cart.entrySet()); }
        if (entries.isEmpty()) b.m("Panier vide : touchez un produit ci-dessous.");
        for (Map.Entry<Long, Long> e : entries) {
            StockManager.Product p = byId.get(e.getKey());
            if (p == null) continue;
            long line = e.getValue() * p.price();
            total += line;
            String pr = Long.toString(p.id());
            b.n(e.getValue() + " × " + p.name() + " = " + money(line), b.act("−1", "pos.sub", "pr", pr), b.act("Retirer", "pos.del", "pr", pr));
        }
        b.g("Total : " + money(total));
        if (can(a, me, Permission.CASHIER)) {
            b.field("f_customer", hibou.available() ? "Client : n° de hibou, nom RP ou @matricule (vide = vente au comptoir)" : "Client : nom RP ou @matricule (vide = vente au comptoir)", "", 32);
            b.m("Vente au comptoir : encaissée tout de suite. Avec un client : une facture lui est envoyée, le stock est réservé et revient si elle est refusée.");
        }
        b.h("Produits");
        if (products.isEmpty()) b.m("Aucun produit : créez-en dans Stock.");
        int shown = 0;
        for (StockManager.Product p : products) {
            if (shown++ >= 90) { b.m("… liste tronquée : utilisez le stock pour désactiver les produits inutiles."); break; }
            String pr = Long.toString(p.id());
            String label = p.name() + " — " + money(p.price()) + " · stock " + p.stock() + (p.low() ? " (bas)" : "");
            if (p.stock() <= 0 || !can(a, me, Permission.CASHIER)) b.line(label + (p.stock() <= 0 ? " · épuisé" : ""), p.stock() <= 0 ? "r" : "n");
            else b.line(label, p.low() ? "r" : "n", b.act("+1", "pos.add", "pr", pr, "q", "1"), b.act("+5", "pos.add", "pr", pr, "q", "5"));
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        if (can(a, me, Permission.CASHIER)) b.button(b.act("Encaisser", "pos.checkout")).button(ViewBuilder.confirm(b.act("Vider le panier", "pos.clear"), "Vider le panier ?"));
        b.button(ViewBuilder.nav("Ventes", "sales", "id", Long.toString(cid)));
        if (can(a, me, Permission.MANAGE_STOCK) || canRead(a, me)) b.button(ViewBuilder.nav("Stock", "stock", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vStock(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("stock", "Stock — " + c.name(), args);
        List<StockManager.Product> products = eco.stock.list(a, cid, true).join();
        long value = 0; int low = 0;
        for (StockManager.Product p : products) { if (p.active()) { value += p.value(); if (p.low()) low++; } }
        b.g(products.size() + " produit(s) · valeur du stock : " + money(value) + (low > 0 ? " · " + low + " en alerte" : ""));
        if (products.isEmpty()) b.m("Aucun produit.");
        int shown = 0;
        for (StockManager.Product p : products) {
            if (shown++ >= 120) { b.m("… liste tronquée."); break; }
            b.line((p.low() && p.active() ? "[BAS] " : "") + p.name() + " (" + p.sku() + ") — prix " + money(p.price()) + " · coût " + money(p.cost()) + " · stock " + p.stock()
                            + (p.minStock() > 0 ? " (seuil " + p.minStock() + ")" : "") + (p.active() ? "" : " · retiré de la vente"),
                    !p.active() ? "m" : p.low() ? "r" : "n", ViewBuilder.nav("Gérer", "stock_item", "id", Long.toString(cid), "pr", Long.toString(p.id())));
        }
        if (can(a, me, Permission.MANAGE_STOCK)) {
            b.h("Nouveau produit");
            b.field("f_sku", "Référence (facultatif)", "", 16).field("f_name", "Nom", "", 40).field("f_price", "Prix de vente (écus)", "", 12)
                    .field("f_cost", "Coût d'achat unitaire (écus)", "", 12).field("f_margin", "Marge en % sur le coût (vide = prix fixe saisi ci-dessus)", "", 7)
                    .field("f_buy", "Prix de rachat aux joueurs, écus par unité (0 = pas de rachat)", "", 12).field("f_qty", "Quantité en stock", "", 7).field("f_min", "Seuil d'alerte", "", 7);
            b.button(b.act("Créer le produit", "stock.create"));
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid))).button(ViewBuilder.nav("Caisse", "pos", "id", Long.toString(cid)))
                .button(ViewBuilder.nav("Recettes", "recipes", "id", Long.toString(cid)));
        return b;
    }

    // ------------------------------------------------------------------ recettes de fabrication

    private ViewBuilder vRecipes(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("recipes", "Recettes — " + c.name(), args);
        List<RecipeManager.Recipe> list = eco.recipes.list(a, cid).join();
        b.m("Une recette consomme des produits du stock pour en fabriquer un autre. Le produit fabriqué entre en stock au coût total des ingrédients.");
        if (list.isEmpty()) b.m("Aucune recette.");
        for (RecipeManager.Recipe r : list) {
            StringBuilder ing = new StringBuilder();
            for (RecipeManager.Ingredient i : r.ingredients()) ing.append(ing.length() > 0 ? ", " : "").append(i.qty()).append(" × ").append(i.name());
            b.line(r.name() + " → " + r.outputQty() + " × " + r.outputName() + " · " + (ing.length() == 0 ? "aucun ingrédient" : ing)
                            + (r.active() ? " · réalisable " + r.craftable() + " fois" : " · désactivée"),
                    !r.active() ? "m" : r.craftable() > 0 ? "n" : "r", ViewBuilder.nav("Ouvrir", "recipe", "id", Long.toString(cid), "rc", Long.toString(r.id())));
        }
        if (can(a, me, Permission.MANAGE_STOCK)) {
            b.h("Nouvelle recette");
            b.field("f_name", "Nom de la recette", "", 40).field("f_sku", "Référence du produit fabriqué (voir Stock)", "", 16).field("f_qty", "Quantité produite par fabrication", "1", 7);
            b.button(b.act("Créer la recette", "recipe.create"));
        }
        b.button(ViewBuilder.nav("Stock", "stock", "id", Long.toString(cid))).button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vRecipe(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long rid = lng(args, "rc");
        Member me = self(a, cid);
        RecipeManager.Recipe r = eco.recipes.get(a, rid).join();
        if (r.companyId() != cid) throw new EconomyException("NOT_FOUND", "Recette introuvable.");
        ViewBuilder b = vb("recipe", r.name(), args);
        boolean edit = can(a, me, Permission.MANAGE_STOCK);
        b.g(r.name() + " → " + r.outputQty() + " × " + r.outputName() + " (" + r.outputSku() + ")" + (r.active() ? "" : " — désactivée"));
        b.h("Ingrédients (par fabrication)");
        if (r.ingredients().isEmpty()) b.m("Aucun ingrédient : ajoutez-en ci-dessous.");
        for (RecipeManager.Ingredient i : r.ingredients()) {
            String t = i.qty() + " × " + i.name() + " (" + i.sku() + ") — en stock : " + i.stock() + (i.stock() < i.qty() ? " · insuffisant" : "");
            if (edit) b.line(t, i.stock() < i.qty() ? "r" : "n", b.act("Retirer", "recipe.ing.del", "rc", Long.toString(rid), "pr", Long.toString(i.productId())));
            else b.line(t, i.stock() < i.qty() ? "r" : "n");
        }
        b.n("Réalisable " + r.craftable() + " fois avec le stock actuel.");
        if (edit) {
            b.h("Ajouter / modifier un ingrédient");
            b.field("f_sku", "Référence du produit consommé", "", 16).field("f_iqty", "Quantité par fabrication", "1", 7);
            b.button(b.act("Enregistrer l'ingrédient", "recipe.ing.set", "rc", Long.toString(rid)));
            b.h("Fabriquer");
            b.field("f_times", "Nombre de fabrications", "1", 5);
            b.button(ViewBuilder.confirm(b.act("Fabriquer", "recipe.craft", "rc", Long.toString(rid)), "Consommer les ingrédients du stock et fabriquer ?"));
            b.h("Fiche");
            b.field("f_rname", "Nom", r.name(), 40).field("f_rqty", "Quantité produite par fabrication", Long.toString(r.outputQty()), 7);
            b.button(b.act("Enregistrer la fiche", "recipe.update", "rc", Long.toString(rid)))
                    .button(b.act(r.active() ? "Désactiver" : "Réactiver", "recipe.toggle", "rc", Long.toString(rid)))
                    .button(ViewBuilder.confirm(b.act("Supprimer", "recipe.delete", "rc", Long.toString(rid)), "Supprimer cette recette ?"));
        }
        b.button(ViewBuilder.nav("Retour", "recipes", "id", Long.toString(cid)));
        return b;
    }

    private String recipeAction(Actor a, String action, Map<String, String> g) {
        long cid = lng(g, "id");
        switch (action) {
            case "recipe.create" -> {
                eco.recipes.create(a, cid, arg(g, "f_name"), arg(g, "f_sku"), qty(arg(g, "f_qty"), "Quantité", false)).join();
                return "Recette créée : ouvrez-la pour ajouter les ingrédients.";
            }
            case "recipe.update" -> { eco.recipes.update(a, lng(g, "rc"), arg(g, "f_rname"), qty(arg(g, "f_rqty"), "Quantité", false)).join(); return "Fiche enregistrée."; }
            case "recipe.toggle" -> {
                RecipeManager.Recipe r = eco.recipes.get(a, lng(g, "rc")).join();
                eco.recipes.setActive(a, r.id(), !r.active()).join();
                return r.active() ? "Recette désactivée." : "Recette réactivée.";
            }
            case "recipe.delete" -> { eco.recipes.delete(a, lng(g, "rc")).join(); return "Recette supprimée."; }
            case "recipe.ing.set" -> { eco.recipes.setIngredient(a, lng(g, "rc"), arg(g, "f_sku"), qty(arg(g, "f_iqty"), "Quantité", false)).join(); return "Ingrédient enregistré."; }
            case "recipe.ing.del" -> { eco.recipes.removeIngredient(a, lng(g, "rc"), lng(g, "pr")).join(); return "Ingrédient retiré."; }
            case "recipe.craft" -> {
                long times = qty(arg(g, "f_times"), "Nombre de fabrications", false);
                long made = eco.recipes.craft(a, lng(g, "rc"), times).join();
                return made + " produit(s) fabriqué(s) : ingrédients retirés du stock, produit ajouté.";
            }
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        }
    }

    // ================================================================== services (demandes d'objets contre recompense)

    private static final int SERVICE_PAGE = 12;

    private String serviceLine(ServiceManager.Request r) {
        return "n°" + r.id() + " · " + r.qty() + " × " + r.blockLabel() + " · " + money(r.reward()) + (r.note().isBlank() ? "" : " · " + clip(r.note(), 60));
    }

    /** Tableau des services demandes par les entreprises : tout joueur peut en accepter. */
    private ViewBuilder vServiceBoard(Actor a, Map<String, String> args) {
        ViewBuilder b = vb("svc_board", "Services demandés", args);
        String q = args.containsKey("q") ? arg(args, "q") : arg(args, "f_q");
        int pg = 0;
        try { pg = Math.max(0, Integer.parseInt(arg(args, "pg"))); } catch (NumberFormatException ignored) { }
        List<ServiceManager.Request> mine = eco.services.mine(a).join();
        boolean any = false;
        for (ServiceManager.Request r : mine) {
            if (!r.status().equals("ACCEPTED")) continue;
            if (!any) { b.h("Vos services en cours"); any = true; }
            b.line(r.companyName() + " — " + serviceLine(r) + " — apportez les objets au patron, il validera et vous serez payé.", "g",
                    ViewBuilder.confirm(b.act("Abandonner", "svc.release", "sv", Long.toString(r.id())), "Abandonner ce service ? La demande redeviendra ouverte."));
        }
        boolean paid = false;
        for (ServiceManager.Request r : mine) {
            if (!r.status().equals("PAID")) continue;
            if (!paid) { b.h("Derniers services payés"); paid = true; }
            b.m(r.companyName() + " — " + serviceLine(r));
        }
        b.h("Demandes ouvertes");
        List<ServiceManager.Request> open = eco.services.listOpen(a, q, SERVICE_PAGE + 1, pg * SERVICE_PAGE).join();
        if (open.isEmpty()) b.m(q.isBlank() ? "Aucune entreprise ne demande de service pour le moment." : "Aucune demande ne correspond à cette recherche.");
        for (int i = 0; i < Math.min(SERVICE_PAGE, open.size()); i++) {
            ServiceManager.Request r = open.get(i);
            if (r.createdBy().equals(a.id())) { b.m(r.companyName() + " — " + serviceLine(r) + " (votre demande)"); continue; }
            b.line(r.companyName() + " — " + serviceLine(r), "n", ViewBuilder.confirm(b.act("Accepter", "svc.accept", "sv", Long.toString(r.id()), "q", q, "pg", Integer.toString(pg)),
                    "Accepter ? Vous apporterez " + r.qty() + " × " + r.blockLabel() + " au patron de « " + r.companyName() + " » : après sa validation, vous recevrez " + money(r.reward()) + "."));
        }
        b.m("Acceptez une demande, apportez les objets au patron de l'entreprise : une fois qu'il valide, l'entreprise vous verse la récompense.");
        b.field("f_q", "Filtrer (bloc ou entreprise)", q, 32);
        b.button(ViewBuilder.nav("Retour", "main")).button(b.act("Filtrer", "svc.search"));
        if (pg > 0) b.button(b.act("Précédent", "svc.search", "q", q, "pg", Integer.toString(pg - 1)));
        if (open.size() > SERVICE_PAGE) b.button(b.act("Suivant", "svc.search", "q", q, "pg", Integer.toString(pg + 1)));
        return b;
    }

    /** Demandes de l'entreprise : le patron valide la remise des objets (virement) ou annule. */
    private ViewBuilder vServiceCompany(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        boolean manage = can(a, me, Permission.MANAGE_FINANCES);
        ViewBuilder b = vb("svc_company", "Services — " + c.name(), args);
        List<ServiceManager.Request> list = eco.services.forCompany(a, cid).join();
        b.m("Demandez des objets aux joueurs (blocs, minerais, lingots…) : un joueur accepte, vous les apporte, vous validez, et la caisse de l'entreprise lui verse la récompense.");
        if (list.isEmpty()) b.m("Aucune demande de service.");
        for (ServiceManager.Request r : list) {
            String who = r.workerName() == null ? "" : " · pris par " + r.workerName();
            String txt = serviceLine(r) + " · " + statusFr(r.status()) + who;
            List<Btn> btns = new ArrayList<>();
            String sv = Long.toString(r.id());
            if (manage && r.status().equals("ACCEPTED"))
                btns.add(ViewBuilder.confirm(b.act("Valider", "svc.validate", "sv", sv), r.workerName() + " a-t-il apporté " + r.qty() + " × " + r.blockLabel()
                        + " ? " + money(r.reward()) + " lui seront virés depuis la caisse de l'entreprise."));
            if (manage && (r.status().equals("ACCEPTED") || r.status().equals("OPEN")))
                btns.add(ViewBuilder.confirm(b.act("Annuler", "svc.cancel", "sv", sv), "Annuler cette demande de service ?"));
            b.line(txt, r.status().equals("ACCEPTED") ? "g" : r.status().equals("OPEN") ? "n" : "m", btns.toArray(new Btn[0]));
        }
        if (manage) b.button(ViewBuilder.nav("Demander un service", "svc_new", "id", Long.toString(cid)));
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid)));
        return b;
    }

    /** Nouvelle demande : on cherche un objet du serveur, puis on indique quantite et recompense. */
    private ViewBuilder vServiceNew(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("svc_new", "Demander un service — " + c.name(), args);
        if (!can(a, me, Permission.MANAGE_FINANCES)) {
            b.r("Seuls le patron et les gérants peuvent demander un service.");
            b.button(ViewBuilder.nav("Retour", "svc_company", "id", Long.toString(cid)));
            return b;
        }
        if (!catalog.available()) {
            b.r("La liste des objets du serveur n'est pas disponible pour le moment.");
            b.button(ViewBuilder.nav("Retour", "svc_company", "id", Long.toString(cid)));
            return b;
        }
        b.g("Caisse de l'entreprise : " + money(eco.bank.businessBalance(a, cid).join()) + " (elle doit couvrir toutes les récompenses promises).");
        Optional<ItemCatalog.Entry> chosen = catalog.get(arg(args, "blk"));
        if (chosen.isPresent()) {
            b.g("Objet demandé : " + chosen.get().label() + "  [" + chosen.get().id() + "]");
            b.field("f_qty", "Quantité demandée", "", 7).field("f_reward", "Récompense versée au joueur (écus)", "", 12).field("f_note", "Précision (facultatif)", "", ServiceManager.MAX_NOTE);
            b.button(b.act("Publier la demande", "svc.create")).button(b.act("Changer de bloc", "svc.pick", "blk", ""));
        } else {
            String q = args.containsKey("q") ? arg(args, "q") : arg(args, "f_q");
            int pg = 0;
            try { pg = Math.max(0, Integer.parseInt(arg(args, "pg"))); } catch (NumberFormatException ignored) { }
            List<ItemCatalog.Entry> found = catalog.search(q, SERVICE_PAGE + 1, pg * SERVICE_PAGE);
            b.m("Cherchez un objet par son nom (en anglais, ex : oak log, iron ingot, raw gold, coal) puis choisissez-le.");
            if (found.isEmpty()) b.m("Aucun objet trouvé.");
            for (int i = 0; i < Math.min(SERVICE_PAGE, found.size()); i++) {
                ItemCatalog.Entry e = found.get(i);
                b.line(e.label() + "  [" + e.id() + "]", "n", b.act("Choisir", "svc.pick", "blk", e.id()));
            }
            b.field("f_q", "Chercher un objet", q, 32);
            b.button(b.act("Chercher", "svc.search"));
            if (pg > 0) b.button(b.act("Précédent", "svc.search", "q", q, "pg", Integer.toString(pg - 1)));
            if (found.size() > SERVICE_PAGE) b.button(b.act("Suivant", "svc.search", "q", q, "pg", Integer.toString(pg + 1)));
        }
        b.button(ViewBuilder.nav("Retour", "svc_company", "id", Long.toString(cid)));
        return b;
    }

    private String serviceAction(Actor a, String action, Map<String, String> g) {
        switch (action) {
            case "svc.search", "svc.pick" -> { return ""; }
            case "svc.create" -> {
                ItemCatalog.Entry e = catalog.get(arg(g, "blk")).orElseThrow(() -> new EconomyException("BAD_ARG", "Choisissez d'abord un objet."));
                eco.services.create(a, lng(g, "id"), e.id(), e.label(), qty(arg(g, "f_qty"), "Quantité", false), amount(arg(g, "f_reward")), arg(g, "f_note")).join();
                return "Demande publiée : les joueurs la voient dans « Services demandés ».";
            }
            case "svc.accept" -> {
                ServiceManager.Request r = eco.services.accept(a, lng(g, "sv")).join();
                return "Demande acceptée : apportez " + r.qty() + " × " + r.blockLabel() + " au patron de « " + r.companyName() + " » pour être payé.";
            }
            case "svc.release" -> { eco.services.release(a, lng(g, "sv")).join(); return "Service abandonné : la demande est de nouveau ouverte."; }
            case "svc.validate" -> {
                ServiceManager.Request r = eco.services.get(a, lng(g, "sv")).join();
                eco.services.validate(a, r.id()).join();
                return "Service validé : " + money(r.reward()) + " virés à " + r.workerName() + ".";
            }
            case "svc.cancel" -> { eco.services.cancel(a, lng(g, "sv")).join(); return "Demande annulée."; }
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        }
    }

    private ViewBuilder vStockItem(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long pid = lng(args, "pr");
        Member me = self(a, cid);
        StockManager.Product p = eco.stock.get(a, pid).join();
        if (p.companyId() != cid) throw new EconomyException("NOT_FOUND", "Produit introuvable.");
        ViewBuilder b = vb("stock_item", p.name(), args);
        b.g(p.name() + " (" + p.sku() + ")" + (p.active() ? "" : " — retiré de la vente"));
        b.n("Prix de vente " + money(p.price()) + " · coût moyen " + money(p.cost()) + " · marge " + money(p.price() - p.cost())
                + (p.marginBp() >= 0 ? " (fixée à " + marginText(p.marginBp()) + " % : le prix suit le coût)" : " (prix fixe)"));
        b.n(p.buyback() > 0 ? "Rachat aux joueurs : " + money(p.buyback()) + " l'unité" : "Pas de rachat aux joueurs.");
        b.n("Stock : " + p.stock() + " · valeur " + money(p.value()) + (p.minStock() > 0 ? " · seuil d'alerte " + p.minStock() : ""));
        b.h("Derniers mouvements");
        List<StockManager.Movement> mv = eco.stock.movements(a, pid, 12).join();
        if (mv.isEmpty()) b.m("Aucun mouvement.");
        for (StockManager.Movement m : mv)
            b.m(date(m.createdAt()) + " " + moveFr(m.reason()) + " " + (m.delta() > 0 ? "+" : "") + m.delta() + (m.actor().isEmpty() ? "" : " · " + m.actor()) + (m.note().isEmpty() ? "" : " · " + clip(m.note(), 30)));
        if (can(a, me, Permission.MANAGE_STOCK)) {
            b.field("f_name", "Nom", p.name(), 40).field("f_price", "Prix de vente fixe (écus), ignoré si une marge est indiquée", Long.toString(p.price()), 12)
                    .field("f_margin", "Marge en % sur le coût (vide = prix fixe)", marginText(p.marginBp()), 7).field("f_buy", "Prix de rachat aux joueurs, écus par unité (0 = pas de rachat)", Long.toString(p.buyback()), 12)
                    .field("f_min", "Seuil d'alerte", Long.toString(p.minStock()), 7)
                    .field("f_qty", "Quantité (réappro, perte, ou nouvel inventaire)", "", 7).field("f_cost", "Coût d'achat unitaire du réappro (vide = coût actuel)", "", 12).field("f_note", "Note", "", 60);
            b.button(b.act("Enregistrer la fiche", "stock.update")).button(b.act("Réapprovisionner", "stock.restock"))
                    .button(b.act("Inventaire (fixer le stock)", "stock.adjust")).button(ViewBuilder.confirm(b.act("Perte / casse", "stock.loss"), "Retirer cette quantité du stock sans vente ?"))
                    .button(b.act(p.active() ? "Retirer de la vente" : "Remettre en vente", "stock.toggle"));
        }
        b.button(ViewBuilder.nav("Retour", "stock", "id", Long.toString(cid)));
        return b;
    }

    private static String moveFr(String r) {
        return switch (r) {
            case "RESTOCK" -> "Entrée"; case "SALE" -> "Vente"; case "RETURN" -> "Retour"; case "ADJUST" -> "Inventaire"; case "LOSS" -> "Perte"; default -> r;
        };
    }

    private ViewBuilder vBuyback(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("buyback", "Rachat de minerais — " + c.name(), args);
        b.m("Le patron fixe le prix de rachat de chaque article. Le rachat paie le joueur depuis la banque de l'entreprise, fait entrer le stock au prix de rachat et garde une facture de rachat.");
        List<StockManager.Product> products = eco.stock.list(a, cid, false).join();
        String sel = args.get("pr");
        StockManager.Product chosen = null;
        b.h("Articles");
        if (products.isEmpty()) b.m("Aucun article : créez-les dans Stock.");
        for (StockManager.Product p : products) {
            if (sel != null && sel.equals(Long.toString(p.id()))) chosen = p;
            List<Btn> btns = new ArrayList<>();
            btns.add(ViewBuilder.nav("Choisir", "buyback", "id", Long.toString(cid), "pr", Long.toString(p.id())));
            b.line(p.name() + " — " + (p.buyback() > 0 ? "rachat " + money(p.buyback()) + " l'unité" : "pas de rachat") + " · coût moyen " + money(p.cost()) + " · prix de vente " + money(p.price())
                    + (p.marginBp() >= 0 ? " (marge " + marginText(p.marginBp()) + " %)" : "") + " · stock " + p.stock(), p.buyback() > 0 ? "n" : "m", btns.toArray(new Btn[0]));
        }
        if (chosen != null) {
            b.h("Article choisi : " + chosen.name());
            if (can(a, me, Permission.MANAGE_STOCK)) {
                b.field("f_buy", "Tarif de rachat, écus par unité (0 = arrêter le rachat)", Long.toString(chosen.buyback()), 12);
                b.field("f_seller", hibou.available() ? "Vendeur : n° de hibou ou nom RP" : "Vendeur : nom RP", "", 32).field("f_qty", "Quantité apportée", "", 7);
                b.button(b.act("Fixer le tarif", "buyback.price", "pr", Long.toString(chosen.id()))).button(ViewBuilder.confirm(b.act("Payer le vendeur", "buyback.pay", "pr", Long.toString(chosen.id())), "Payer le vendeur depuis la banque de l'entreprise ?"));
            } else b.m("Vous pouvez consulter, mais le droit « Gérer le stock » est nécessaire pour racheter.");
        }
        b.h("Dernières factures de rachat");
        List<BuybackManager.Buyback> list = eco.buybacks.list(a, cid, 15).join();
        if (list.isEmpty()) b.m("Aucun rachat.");
        for (BuybackManager.Buyback r : list) b.n(r.number() + " · " + date(r.createdAt()) + " · " + r.seller() + " · " + r.qty() + " × " + r.productName() + " à " + money(r.unitPrice()) + " = " + money(r.total()) + " · par " + r.by());
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid))).button(ViewBuilder.nav("Stock", "stock", "id", Long.toString(cid)));
        if (can(a, me, Permission.VIEW_ACCOUNTING)) b.button(ViewBuilder.nav("Comptabilité", "acct", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vSales(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        ViewBuilder b = vb("sales", "Ventes — " + c.name(), args);
        List<SalesManager.Sale> list = eco.sales.list(a, cid, null, 30, 0).join();
        if (list.isEmpty()) b.m("Aucune vente.");
        for (SalesManager.Sale s : list) {
            String st = switch (s.status()) { case "PAID" -> "Payée"; case "PENDING" -> "En attente de paiement"; default -> "Annulée"; };
            List<Btn> btns = new ArrayList<>();
            btns.add(ViewBuilder.nav("Détail", "sale", "id", Long.toString(cid), "s", Long.toString(s.id())));
            boolean cancellable = !s.status().equals("CANCELLED") && (s.payment().equals("CASH") ? can(a, me, Permission.MANAGE_FINANCES) : s.status().equals("PENDING") && can(a, me, Permission.CASHIER));
            if (cancellable) btns.add(ViewBuilder.confirm(b.act("Annuler", "sale.cancel", "s", Long.toString(s.id())), "Annuler cette vente et remettre les articles en stock ?"));
            b.line(s.number() + " · " + date(s.createdAt()) + " · " + s.customer() + " · " + money(s.total()) + " · " + st + " · " + s.cashier(),
                    s.status().equals("PAID") ? "g" : s.status().equals("PENDING") ? "n" : "m", btns.toArray(new Btn[0]));
        }
        b.button(ViewBuilder.nav("Retour", "company", "id", Long.toString(cid))).button(ViewBuilder.nav("Caisse", "pos", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vSale(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long sid = lng(args, "s");
        ViewBuilder b = vb("sale", "Détail de la vente", args);
        SalesManager.Sale sale = eco.sales.list(a, cid, null, 100, 0).join().stream().filter(s -> s.id() == sid).findFirst()
                .orElseThrow(() -> new EconomyException("NOT_FOUND", "Vente introuvable (trop ancienne pour cet écran)."));
        b.g(sale.number() + " — " + sale.customer() + " — " + money(sale.total()));
        b.m(date(sale.createdAt()) + " · caissier : " + sale.cashier() + " · " + (sale.payment().equals("CASH") ? "au comptoir" : "par facture"));
        for (SalesManager.Line l : eco.sales.lines(a, sid).join()) b.n(l.qty() + " × " + l.name() + " à " + money(l.unitPrice()) + " = " + money(l.total()));
        if (can(a, self(a, cid), Permission.VIEW_ACCOUNTING)) b.m("Coût : " + money(sale.costTotal()) + " · marge : " + money(sale.margin()));
        b.button(ViewBuilder.nav("Retour", "sales", "id", Long.toString(cid)));
        return b;
    }

    private long[] period(String per) {
        long now = clock.getAsLong();
        long start = switch (per == null ? "week" : per) {
            case "day" -> java.time.LocalDate.ofInstant(Instant.ofEpochMilli(now), zone()).atStartOfDay(zone()).toInstant().toEpochMilli();
            case "month" -> now - 30 * DAY;
            case "all" -> 0;
            default -> now - 7 * DAY;
        };
        return new long[]{start, "all".equals(per) ? Long.MAX_VALUE : now + 1};
    }

    private static String periodFr(String per) {
        return switch (per == null ? "week" : per) { case "day" -> "aujourd'hui"; case "month" -> "30 derniers jours"; case "all" -> "depuis toujours"; default -> "7 derniers jours"; };
    }

    private ViewBuilder vAcct(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        String per = args.getOrDefault("per", "week");
        long[] range = period(per);
        AccountingManager.Report r = eco.accounting.report(a, cid, range[0], range[1]).join();
        ViewBuilder b = vb("acct", "Comptabilité — " + c.name(), args);
        b.m("Période : " + periodFr(per) + ". Calculée depuis la banque, les ventes et le stock : elle ne peut pas contredire le solde réel.");
        b.h("Compte de résultat");
        b.n("Ventes (" + r.salesCount() + ") : " + money(r.salesRevenue()));
        b.n("Autres factures encaissées : " + money(r.otherRevenue()));
        b.n("Produits saisis à la main : " + money(r.manualIncome()));
        b.g("Total des produits : " + money(r.revenue()));
        b.n("Coût des marchandises vendues : " + money(r.costOfGoods()));
        b.n("Salaires : " + money(r.salaries()));
        b.n("Impôts : " + money(r.taxes()));
        b.n("Factures payées (achats, services) : " + money(r.invoicesPaid()));
        b.n("Charges saisies à la main : " + money(r.manualExpenses()));
        b.r("Total des charges : " + money(r.expenses()));
        b.line("Résultat : " + money(r.result()) + " · marge brute sur les ventes : " + money(r.grossMargin()), r.result() >= 0 ? "g" : "r");
        b.h("Trésorerie (banque de l'entreprise)");
        b.n("Solde actuel : " + money(r.bankBalance()));
        b.n("Entrées : " + money(r.bankIn()) + " · sorties : " + money(r.bankOut()));
        b.n("Dont rachats de marchandise aux joueurs : " + money(r.buybackTotal()) + " (entrent en stock, ne sont pas une charge)");
        b.h("Bilan simplifié (à ce jour)");
        b.n("Actif — banque " + money(r.bankBalance()) + " · stock " + money(r.stockValue()) + " · stock réservé " + money(r.reservedStock()) + " · factures à encaisser " + money(r.receivables()));
        b.n("Passif — impôts à payer : " + money(r.liabilities()));
        b.g("Capitaux propres : " + money(r.equity()));
        b.h("Meilleurs produits");
        List<AccountingManager.TopProduct> top = eco.accounting.topProducts(a, cid, range[0], range[1], 5).join();
        if (top.isEmpty()) b.m("Aucune vente sur la période.");
        for (AccountingManager.TopProduct t : top) b.n(t.name() + " : " + t.qty() + " vendu(s) · " + money(t.revenue()) + " · marge " + money(t.margin()));
        String ids = Long.toString(cid);
        b.button(ViewBuilder.nav("Retour", "company", "id", ids)).button(ViewBuilder.nav("Journal", "acct_journal", "id", ids, "per", per))
                .button(ViewBuilder.nav("Écritures manuelles", "acct_manual", "id", ids)).button(ViewBuilder.nav("Ventes", "sales", "id", ids))
                .button(ViewBuilder.nav("Rachats et tarifs", "buyback", "id", ids))
                .button(ViewBuilder.nav("Aujourd'hui", "acct", "id", ids, "per", "day")).button(ViewBuilder.nav("7 jours", "acct", "id", ids, "per", "week"))
                .button(ViewBuilder.nav("30 jours", "acct", "id", ids, "per", "month")).button(ViewBuilder.nav("Tout", "acct", "id", ids, "per", "all"));
        return b;
    }

    private ViewBuilder vAcctJournal(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        String per = args.getOrDefault("per", "week");
        long[] range = period(per);
        ViewBuilder b = vb("acct_journal", "Journal — " + periodFr(per), args);
        List<AccountingManager.JournalEntry> list = eco.accounting.journal(a, cid, range[0], range[1], 100).join();
        if (list.isEmpty()) b.m("Aucune écriture sur la période.");
        for (AccountingManager.JournalEntry e : list) b.n(date(e.at()) + " · " + clip(e.label(), 56) + "\n    Débit " + e.debit() + " / Crédit " + e.credit() + " : " + money(e.amount()));
        b.button(ViewBuilder.nav("Retour", "acct", "id", Long.toString(cid), "per", per));
        return b;
    }

    private ViewBuilder vAcctManual(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        ViewBuilder b = vb("acct_manual", "Écritures manuelles", args);
        b.m("Pour ce que le jeu ne voit pas (loyer, aide, prime…). Une écriture manuelle n'ajoute ni ne retire d'argent en banque : elle ne sert qu'à la comptabilité.");
        List<AccountingManager.Manual> list = eco.accounting.manualEntries(a, cid, 30).join();
        if (list.isEmpty()) b.m("Aucune écriture.");
        for (AccountingManager.Manual m : list)
            b.line(date(m.entryAt()) + " · " + (m.kind().equals("INCOME") ? "Produit" : "Charge") + " " + m.category() + " · " + clip(m.label(), 40) + " · " + money(m.amount()) + " · " + m.createdBy(),
                    m.kind().equals("INCOME") ? "g" : "r", ViewBuilder.confirm(b.act("Supprimer", "acct.manual.del", "i", Long.toString(m.id())), "Supprimer cette écriture ?"));
        b.field("f_cat", "Catégorie (ex : Loyer, Aide)", "", 24).field("f_label", "Libellé", "", 80).field("f_amount", "Montant (écus)", "", 14);
        b.button(ViewBuilder.nav("Retour", "acct", "id", Long.toString(cid))).button(b.act("Ajouter un produit", "acct.manual", "kind", "income")).button(b.act("Ajouter une charge", "acct.manual", "kind", "expense"));
        return b;
    }

    /** Client d'une vente : vide = comptoir ; @matricule ou @nom = entreprise ; sinon joueur. */
    private Object[] saleCustomer(Actor a, String raw) {
        String t = raw == null ? "" : raw.trim();
        if (t.isEmpty()) return new Object[]{null, null};
        if (t.startsWith("@")) { Company co = companyByName(t.substring(1)); return new Object[]{AccountRef.business(co.id()), co.name()}; }
        PlayerManager.PlayerRef p = invoiceRecipient(a, t);
        return new Object[]{AccountRef.personal(p.uuid()), rp(p)};
    }

    private String saleAction(Actor a, String action, Map<String, String> g) {
        long cid = lng(g, "id");
        Map<Long, Long> cart = cart(a, cid);
        switch (action) {
            case "pos.add" -> {
                long pr = lng(g, "pr");
                long q = qty(g.getOrDefault("q", "1"), "Quantité", false);
                StockManager.Product p = eco.stock.get(a, pr).join();
                if (p.companyId() != cid || !p.active()) throw new EconomyException("NOT_FOUND", "Produit introuvable.");
                synchronized (cart) {
                    long now = cart.getOrDefault(pr, 0L) + q;
                    if (now > p.stock()) throw new EconomyException("OUT_OF_STOCK", "Stock insuffisant pour « " + p.name() + " » : " + p.stock() + " disponible(s).");
                    if (cart.size() >= SalesManager.MAX_LINES && !cart.containsKey(pr)) throw new EconomyException("CART_LIMIT", "Trop de lignes dans le panier.");
                    cart.put(pr, now);
                }
                return "";
            }
            case "pos.sub" -> { long pr = lng(g, "pr"); synchronized (cart) { long v = cart.getOrDefault(pr, 0L) - 1; if (v <= 0) cart.remove(pr); else cart.put(pr, v); } return ""; }
            case "pos.del" -> { synchronized (cart) { cart.remove(lng(g, "pr")); } return ""; }
            case "pos.clear" -> { cart.clear(); return "Panier vidé."; }
            case "pos.checkout" -> {
                List<SalesManager.Item> items;
                synchronized (cart) { items = cart.entrySet().stream().map(e -> new SalesManager.Item(e.getKey(), e.getValue())).toList(); }
                Object[] cust = saleCustomer(a, arg(g, "f_customer"));
                long id = eco.sales.checkout(a, cid, items, (AccountRef) cust[0], (String) cust[1]).join();
                cart.clear();
                SalesManager.Sale s = eco.sales.list(a, cid, null, 5, 0).join().stream().filter(x -> x.id() == id).findFirst().orElse(null);
                return s == null ? "Vente enregistrée." : s.payment().equals("CASH")
                        ? "Vente " + s.number() + " encaissée : " + money(s.total()) + "."
                        : "Vente " + s.number() + " : facture de " + money(s.total()) + " envoyée à " + s.customer() + ".";
            }
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        }
    }

    private String stockAction(Actor a, String action, Map<String, String> g) {
        long cid = lng(g, "id");
        switch (action) {
            case "stock.create" -> {
                eco.stock.create(a, cid, arg(g, "f_sku"), arg(g, "f_name"), amountOrZero(arg(g, "f_price")), amountOrZero(arg(g, "f_cost")),
                        qty(arg(g, "f_qty"), "Quantité", true), qty(arg(g, "f_min"), "Seuil", true), marginBp(arg(g, "f_margin")), amountOrZero(arg(g, "f_buy"))).join();
                return "Produit créé.";
            }
            case "stock.update" -> {
                eco.stock.update(a, lng(g, "pr"), arg(g, "f_name"), amountOrZero(arg(g, "f_price")), qty(arg(g, "f_min"), "Seuil", true), true,
                        marginBp(arg(g, "f_margin")), amountOrZero(arg(g, "f_buy"))).join();
                return "Fiche enregistrée.";
            }
            case "stock.toggle" -> {
                StockManager.Product p = eco.stock.get(a, lng(g, "pr")).join();
                eco.stock.update(a, p.id(), p.name(), p.price(), p.minStock(), !p.active()).join();
                return p.active() ? "Produit retiré de la vente." : "Produit remis en vente.";
            }
            case "stock.restock" -> {
                String cost = arg(g, "f_cost");
                eco.stock.restock(a, lng(g, "pr"), qty(arg(g, "f_qty"), "Quantité", false), cost.isEmpty() ? -1 : amountOrZero(cost), arg(g, "f_note")).join();
                return "Stock réapprovisionné (coût moyen recalculé).";
            }
            case "stock.adjust" -> { eco.stock.adjust(a, lng(g, "pr"), qty(arg(g, "f_qty"), "Quantité", true), arg(g, "f_note")).join(); return "Inventaire enregistré."; }
            case "stock.loss" -> { eco.stock.loss(a, lng(g, "pr"), qty(arg(g, "f_qty"), "Quantité", false), arg(g, "f_note")).join(); return "Perte enregistrée."; }
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        }
    }

    // ================================================================== actions

    private String perform(Actor a, String action, Map<String, String> g) {
        if (action.startsWith("adm.") && !action.startsWith("adm.census.")) requireAdmin(a); // le recensement est controle par le service (employes de la couronne)
        return switch (action) {
            // --- académie
            case "acad.house.create", "acad.house.delete", "acad.student.add", "acad.student.remove", "acad.student.house",
                 "acad.points", "acad.points.multi", "acad.parch" -> academyAction(a, action, g);
            // --- journal (Citizen Journal)
            case "jou.publish", "jou.draft", "jou.delete", "jou.new", "jou.meta", "jou.add", "jou.block", "jou.up", "jou.down", "jou.rmblock", "jou.propose" -> journalAction(a, action, g);
            // --- compte personnel
            case "pos.add", "pos.sub", "pos.del", "pos.clear", "pos.checkout" -> saleAction(a, action, g);
            case "stock.create", "stock.update", "stock.toggle", "stock.restock", "stock.adjust", "stock.loss" -> stockAction(a, action, g);
            case "recipe.create", "recipe.update", "recipe.toggle", "recipe.delete", "recipe.ing.set", "recipe.ing.del", "recipe.craft" -> recipeAction(a, action, g);
            case "svc.search", "svc.pick", "svc.create", "svc.accept", "svc.release", "svc.validate", "svc.cancel" -> serviceAction(a, action, g);
            case "buyback.price" -> {
                StockManager.Product p = eco.stock.get(a, lng(g, "pr")).join();
                eco.stock.update(a, p.id(), p.name(), p.price(), p.minStock(), p.active(), p.marginBp(), amountOrZero(arg(g, "f_buy"))).join();
                yield "Tarif de rachat enregistré.";
            }
            case "buyback.pay" -> {
                PlayerManager.PlayerRef seller = invoiceRecipient(a, arg(g, "f_seller"));
                long id = eco.buybacks.buy(a, lng(g, "pr"), seller.uuid(), qty(arg(g, "f_qty"), "Quantité", false)).join();
                BuybackManager.Buyback r = eco.buybacks.list(a, lng(g, "id"), 5).join().stream().filter(x -> x.id() == id).findFirst().orElse(null);
                yield r == null ? "Rachat enregistré." : "Facture de rachat " + r.number() + " : " + r.qty() + " × " + r.productName() + ", " + money(r.total()) + " versés à " + r.seller() + ".";
            }
            case "sale.cancel" -> { eco.sales.cancel(a, lng(g, "s")).join(); yield "Vente annulée, articles remis en stock."; }
            case "acct.manual" -> {
                eco.accounting.addManual(a, lng(g, "id"), arg(g, "kind").equals("income"), arg(g, "f_cat"), arg(g, "f_label"), amount(arg(g, "f_amount"))).join();
                yield "Écriture ajoutée.";
            }
            case "acct.manual.del" -> { eco.accounting.deleteManual(a, lng(g, "i")).join(); yield "Écriture supprimée."; }
            case "bank.sav.deposit" -> {
                long amt = amount(arg(g, "f_amount"));
                eco.savings.deposit(a, txId(a, g, action), amt).join();
                yield money(amt) + " versés sur le Livret A.";
            }
            case "bank.sav.withdraw" -> {
                long amt = amount(arg(g, "f_amount"));
                eco.savings.withdraw(a, txId(a, g, action), amt).join();
                yield money(amt) + " retirés du Livret A vers votre compte.";
            }
            case "bank.search" -> "";
            case "bank.livret.open" -> { eco.savings.openLivret(a, uuid(g, "p")).join(); yield "Livret A ouvert."; }
            case "bank.premium.open" -> {
                eco.savings.openPremium(a, uuid(g, "p"), txId(a, g, action + ":" + g.get("p"))).join();
                yield "Compte Premium ouvert.";
            }
            case "house.offer" -> {
                UUID t = player(a, arg(g, "f_player")).uuid();
                eco.houses.offer(a, lng(g, "id"), lng(g, "hid"), t, amount(arg(g, "f_rent"))).join();
                g.put("_go", "houses");
                yield "Offre envoyée : le joueur doit l'accepter dans sa banque (3 jours).";
            }
            case "house.end" -> { eco.houses.end(a, lng(g, "id"), lng(g, "hid")).join(); yield "La maison est de nouveau libre."; }
            case "house.accept" -> {
                HouseManager.House h = eco.houses.accept(a, lng(g, "hid")).join();
                yield "Vous louez « " + h.name() + " » : " + money(h.rent()) + " payés, prochain loyer le " + date(h.paidUntil()) + ".";
            }
            case "house.refuse" -> { eco.houses.refuse(a, lng(g, "hid")).join(); yield "Offre refusée."; }
            case "house.leave" -> { eco.houses.leave(a, lng(g, "hid")).join(); yield "Vous avez rendu la maison."; }
            case "bank.acadcoins" -> academyCoinBuyback(a, g);
            case "loan.eval" -> {
                if (!arg(g, "f_player").isBlank()) g.put("p", player(a, arg(g, "f_player")).uuid().toString());
                if (arg(g, "p").isBlank()) throw new EconomyException("BAD_TARGET", "Indiquez le citoyen (nom RP" + (hibou.available() ? " ou n° de hibou" : "") + ").");
                g.put("amt", Long.toString(amount(arg(g, "f_amount"))));
                g.put("days", Integer.toString(days(arg(g, "f_days"))));
                g.put("_go", "loan_new");
                yield "Risque évalué.";
            }
            case "loan.offer" -> {
                long id = eco.loans.offer(a, uuid(g, "p"), amount(arg(g, "f_amount")), days(arg(g, "f_days")), pctBp(arg(g, "f_rate"))).join();
                g.put("_go", "loans");
                yield "Offre de prêt n°" + id + " envoyée : le joueur doit l'accepter dans sa banque (3 jours).";
            }
            case "loan.cancel" -> { eco.loans.cancel(a, lng(g, "l")).join(); g.put("_go", "loans"); yield "Offre retirée."; }
            case "bank.loan.accept" -> {
                LoanManager.Loan l = eco.loans.accept(a, lng(g, "l")).join();
                yield "Prêt accepté : " + money(l.principal()) + " versés sur votre compte. " + money(l.dailyAmount()) + " seront prélevés chaque jour.";
            }
            case "bank.loan.refuse" -> { eco.loans.refuse(a, lng(g, "l")).join(); yield "Offre de prêt refusée."; }
            case "bank.loan.repay" -> {
                long paid = eco.loans.repayNow(a, lng(g, "l"), txId(a, g, action)).join();
                yield paid == 0 ? "Remboursement déjà enregistré." : money(paid) + " remboursés à la banque.";
            }
            case "bank.rates.save" -> {
                eco.savings.setRates(a, pctBp(arg(g, "f_rate")), pctBp(arg(g, "f_fee")), amountOrZero(arg(g, "f_price"))).join();
                yield "Taux et tarifs enregistrés.";
            }
            case "bank.maxrate" -> { eco.savings.setMaxRate(a, pctBp(arg(g, "f_max"))).join(); yield "Plafond du taux enregistré."; }
            case "bank.deposit" -> cashDeposit(a, g);
            case "bank.withdraw" -> cashWithdraw(a, g);
            case "bank.transfer" -> {
                long amt = amount(arg(g, "f_amount"));
                UUID to = player(a, arg(g, "f_target")).uuid();
                TxResult r = eco.bank.transfer(a, txId(a, g, action), to, amt, arg(g, "f_desc")).join();
                yield r.replayed() ? "Virement déjà enregistré." : "Virement de " + money(amt) + " effectué.";
            }
            case "adm.staff.hire" -> {
                PlayerManager.PlayerRef p = player(a, arg(g, "f_player"));
                eco.staff.hire(a, p.uuid(), p.name(), arg(g, "f_title"), amountOrZero(arg(g, "f_salary"))).join();
                yield rp(p) + " est maintenant employé de la couronne.";
            }
            case "adm.staff.set" -> { eco.staff.update(a, uuid(g, "p"), arg(g, "f_title"), arg(g, "f_salary").isBlank() ? -1 : amountOrZero(arg(g, "f_salary"))).join(); yield "Employé de la couronne modifié (salaire à la prochaine paie)."; }
            case "adm.staff.fire" -> { eco.staff.fire(a, uuid(g, "p")).join(); yield "Employé renvoyé de la couronne."; }
            case "adm.co.emblem" -> { eco.companies.setEmblem(a, lng(g, "id"), arg(g, "f_emblem")).join(); yield "Emblème modifié."; }
            case "adm.census.save" -> { eco.census.adminSet(a, uuid(g, "p"), arg(g, "f_first"), arg(g, "f_last"), arg(g, "f_age"), arg(g, "f_prof")).join(); yield "Fiche enregistrée."; }
            case "adm.census.unlock" -> { eco.census.adminUnlock(a, uuid(g, "p")).join(); yield "Fiche rouverte : le joueur peut la corriger."; }
            case "adm.census.validate" -> { eco.census.adminValidate(a, uuid(g, "p")).join(); yield "Fiche validée."; }
            case "adm.census.delete" -> { eco.census.adminDelete(a, uuid(g, "p")).join(); yield "Recensement effacé."; }
            case "adm.census.reject" -> { eco.census.adminReject(a, uuid(g, "p"), arg(g, "f_motif")).join(); yield "Demande refusée : le joueur est prévenu."; }
            case "census.request" -> { eco.census.request(a, arg(g, "f_first"), arg(g, "f_last"), arg(g, "f_age")).join(); yield "Demande envoyée au Conseil du royaume."; }
            case "notif.readall" -> { eco.notifications.markAllRead(a.id()).join(); yield "Notifications marquées comme lues."; }

            // --- demandes de creation
            case "req.submit" -> {
                eco.companies.submitRequest(a, arg(g, "f_name"), arg(g, "f_desc"), arg(g, "f_sector"), arg(g, "f_emblem")).join();
                yield "Demande envoyée : elle sera examinée par l'administration.";
            }
            case "req.update" -> {
                eco.companies.updateRequest(a, lng(g, "r"), arg(g, "f_name"), arg(g, "f_desc"), arg(g, "f_sector"), arg(g, "f_emblem")).join();
                yield "Demande corrigée et renvoyée.";
            }

            // --- employes
            case "emp.hire" -> {
                PlayerManager.PlayerRef p = player(a, arg(g, "f_player"));
                eco.employees.hire(a, lng(g, "id"), p.uuid(), p.name(), amountOrZero(arg(g, "f_salary"))).join();
                yield rp(p) + " a été recruté.";
            }
            case "emp.fire" -> { eco.employees.fire(a, lng(g, "id"), uuid(g, "p")).join(); yield "Employé licencié."; }
            case "emp.salary" -> {
                eco.employees.setSalary(a, lng(g, "id"), uuid(g, "p"), amountOrZero(arg(g, "f_salary"))).join();
                yield "Salaire modifié (effet à la prochaine paie).";
            }
            case "emp.grade" -> {
                String gr = arg(g, "g").isBlank() ? arg(g, "f_grade") : arg(g, "g");
                eco.employees.setGrade(a, lng(g, "id"), uuid(g, "p"), gr).join();
                yield "Grade modifié : " + GradeManager.normalize(gr) + ".";
            }
            case "grade.search" -> { if (!g.containsKey("q")) g.put("q", arg(g, "f_q")); yield ""; }
            case "grade.item" -> {
                long cid = lng(g, "id");
                Company co = eco.companies.get(a, cid).join();
                String metier = MetiersWeb.metier(co.matricule(), co.name(), co.sector(), co.emblem());
                if (metier == null) throw new EconomyException("NO_METIER", "Cette entreprise n'a pas de métier réservé (Citizen Métiers).");
                eco.grades.setItem(a, cid, arg(g, "it"), arg(g, "g"), MetiersWeb.objets(metier).size()).join();
                yield "Objet mis à jour.";
            }
            case "shift.start" -> { eco.grades.start(a, lng(g, "id")).join(); yield "Vous prenez votre service. Bon travail !"; }
            case "shift.end" -> { long d = eco.grades.end(a, lng(g, "id")).join(); yield "Fin de service : " + duree(d) + " effectuées."; }
            case "emp.perm" -> {
                long cid = lng(g, "id");
                UUID p = uuid(g, "p");
                Permission perm;
                try { perm = Permission.valueOf(arg(g, "perm")); } catch (IllegalArgumentException e) { throw new EconomyException("BAD_ARG", "Permission inconnue."); }
                Member t = eco.employees.members(a, cid).join().stream().filter(m -> m.player().equals(p)).findFirst()
                        .orElseThrow(() -> new EconomyException("TARGET_UNKNOWN", "Membre introuvable."));
                eco.employees.setPermissions(a, cid, p, t.permissions() ^ perm.bit()).join();
                yield "Permission mise à jour.";
            }
            case "emp.promote" -> { eco.employees.promoteToManager(a, lng(g, "id"), uuid(g, "p")).join(); yield "Gérant nommé."; }
            case "emp.demote" -> { eco.employees.demoteManager(a, lng(g, "id")).join(); yield "Gérant retiré."; }

            // --- caisse de l'entreprise
            case "cbank.deposit" -> {
                long amt = amount(arg(g, "f_amount"));
                TxResult r = eco.bank.businessDeposit(a, lng(g, "id"), txId(a, g, action), amt).join();
                yield r.replayed() ? "Opération déjà enregistrée." : "Apport de " + money(amt) + " versé à la caisse.";
            }
            case "cbank.withdraw" -> {
                long amt = amount(arg(g, "f_amount"));
                TxResult r = eco.bank.businessWithdraw(a, lng(g, "id"), txId(a, g, action), amt).join();
                yield r.replayed() ? "Opération déjà enregistrée." : "Retrait de " + money(amt) + " vers votre compte.";
            }
            case "cbank.pay" -> {
                long amt = amount(arg(g, "f_amount"));
                TxResult r = eco.bank.businessPay(a, lng(g, "id"), recipient(a, arg(g, "f_target")), txId(a, g, action), amt, arg(g, "f_desc")).join();
                yield r.replayed() ? "Paiement déjà enregistré." : "Paiement de " + money(amt) + " effectué.";
            }

            // --- annonces
            case "ann.publish" -> {
                AnnouncementVisibility vis = arg(g, "vis").equals("INTERNAL") ? AnnouncementVisibility.INTERNAL : AnnouncementVisibility.PUBLIC;
                long cid = lng(g, "id");
                AnnouncementCategory cat = category(arg(g, "f_cat"));
                eco.announcements.publish(a, cid, arg(g, "f_title"), arg(g, "f_body"), cat, vis, expiryFromDays(arg(g, "f_days"))).join();
                if (vis == AnnouncementVisibility.PUBLIC) {
                    try { broadcaster.publicAnnouncement(eco.companies.get(a, cid).join().name(), categoryFr(cat), clip(arg(g, "f_title").trim(), 60), clip(arg(g, "f_body").trim(), 400)); }
                    catch (RuntimeException ignored) { /* la diffusion ne doit jamais faire échouer la publication */ }
                }
                yield "Annonce publiée.";
            }
            case "ann.edit" -> {
                long aid = lng(g, "a");
                Announcement old = eco.announcements.companyBoard(a, lng(g, "id"), 200, 0).join().stream().filter(x -> x.id() == aid).findFirst()
                        .orElseThrow(() -> new EconomyException("TARGET_UNKNOWN", "Annonce introuvable."));
                String title = arg(g, "f_title").isEmpty() ? old.title() : arg(g, "f_title");
                String body = arg(g, "f_body").isEmpty() ? old.body() : arg(g, "f_body");
                AnnouncementCategory cat = arg(g, "f_cat").isEmpty() ? old.category() : category(arg(g, "f_cat"));
                Long exp = arg(g, "f_days").isEmpty() ? old.expiresAt() : expiryFromDays(arg(g, "f_days"));
                eco.announcements.edit(a, aid, title, body, cat, old.visibility(), exp).join();
                yield "Annonce modifiée.";
            }
            case "ann.delete" -> { eco.announcements.delete(a, lng(g, "a")).join(); yield "Annonce supprimée."; }

            // --- factures
            case "inv.create" -> {
                AccountRef to = arg(g, "kind").equals("company") ? AccountRef.business(companyByName(arg(g, "f_target")).id()) : AccountRef.personal(invoiceRecipient(a, arg(g, "f_target")).uuid());
                eco.invoices.create(a, lng(g, "id"), to, arg(g, "f_desc"), amount(arg(g, "f_amount")), expiryFromDays(arg(g, "f_due"))).join();
                yield "Facture émise.";
            }
            case "inv.pay" -> { eco.invoices.pay(a, lng(g, "i")).join(); yield "Facture payée."; }
            case "inv.refuse" -> { eco.invoices.refuse(a, lng(g, "i")).join(); yield "Facture refusée."; }
            case "inv.cancel" -> { eco.invoices.cancel(a, lng(g, "i")).join(); yield "Facture annulée."; }

            // --- impots
            case "tax.pay" -> { eco.tax.pay(a, lng(g, "d")).join(); yield "Impôt payé au royaume."; }

            // --- administration : demandes et entreprises
            case "adm.req.accept" -> { eco.companies.accept(a, lng(g, "r"), arg(g, "f_note")).join(); yield "Entreprise créée et activée."; }
            case "adm.req.refuse" -> { eco.companies.refuse(a, lng(g, "r"), arg(g, "f_note")).join(); yield "Demande refusée."; }
            case "adm.req.changes" -> { eco.companies.requestChanges(a, lng(g, "r"), arg(g, "f_note")).join(); yield "Modifications demandées au joueur."; }
            case "adm.co.suspend" -> { eco.companies.setStatus(a, lng(g, "id"), CompanyStatus.SUSPENDED, arg(g, "f_reason")).join(); yield "Entreprise suspendue."; }
            case "adm.co.activate" -> { eco.companies.setStatus(a, lng(g, "id"), CompanyStatus.ACTIVE, arg(g, "f_reason").isEmpty() ? "Réactivation" : arg(g, "f_reason")).join(); yield "Entreprise réactivée."; }
            case "adm.co.close" -> { eco.companies.setStatus(a, lng(g, "id"), CompanyStatus.CLOSED, arg(g, "f_reason")).join(); yield "Entreprise fermée."; }
            case "adm.owner.transfer" -> {
                eco.admin.transferOwnership(a, lng(g, "id"), player(a, arg(g, "f_player")).uuid(), arg(g, "f_reason")).join();
                yield "Propriété transférée.";
            }
            case "adm.emp.demote" -> { eco.employees.demoteManager(a, lng(g, "id")).join(); yield "Gérant retiré."; }
            case "adm.emp.fire" -> { eco.employees.fire(a, lng(g, "id"), uuid(g, "p")).join(); yield "Employé licencié."; }
            case "adm.ann.remove" -> { eco.announcements.adminRemove(a, lng(g, "a"), arg(g, "f_reason")).join(); yield "Annonce retirée."; }
            case "adm.ann.pub" -> {
                boolean off = arg(g, "on").equals("1");
                eco.announcements.setPublicationsSuspended(a, lng(g, "id"), off, arg(g, "f_reason").isEmpty() ? "Modération" : arg(g, "f_reason")).join();
                yield off ? "Publication suspendue pour cette entreprise." : "Publication de nouveau autorisée.";
            }

            // --- administration : taxes
            case "adm.tax.rate" -> {
                TaxKind k = kind(g);
                TaxRate cur = latest(a, k);
                int bp = rateBp(arg(g, "f_rate"));
                eco.tax.setTax(a, k, cur == null ? defaultBase(k) : cur.base(), bp, cur == null || cur.enabled(), cur == null ? TaxMode.DECLARATION : cur.mode()).join();
                yield taxFr(k) + " : " + pct(bp) + " à partir de la prochaine période.";
            }
            case "adm.tax.toggle" -> {
                TaxKind k = kind(g);
                TaxRate cur = latest(a, k);
                if (cur == null) throw new EconomyException("BAD_TAX", "Définissez d'abord un taux.");
                eco.tax.setTax(a, k, cur.base(), cur.rateBp(), !cur.enabled(), cur.mode()).join();
                yield taxFr(k) + (cur.enabled() ? " désactivée" : " activée") + " à partir de la prochaine période.";
            }
            case "adm.tax.mode" -> {
                TaxKind k = kind(g);
                TaxRate cur = latest(a, k);
                if (cur == null) throw new EconomyException("BAD_TAX", "Définissez d'abord un taux.");
                eco.tax.setTax(a, k, cur.base(), cur.rateBp(), cur.enabled(), cur.mode() == TaxMode.AUTO ? TaxMode.DECLARATION : TaxMode.AUTO).join();
                yield "Mode de collecte modifié pour la prochaine période.";
            }
            case "adm.tax.base" -> {
                TaxKind k = kind(g);
                TaxRate cur = latest(a, k);
                if (cur == null) throw new EconomyException("BAD_TAX", "Définissez d'abord un taux.");
                TaxBase nb = cur.base() == TaxBase.REVENUE ? TaxBase.PROFIT : TaxBase.REVENUE;
                eco.tax.setTax(a, k, nb, cur.rateBp(), cur.enabled(), cur.mode()).join();
                yield "Base modifiée : " + (nb == TaxBase.PROFIT ? "bénéfice" : "chiffre d'affaires") + " (prochaine période).";
            }
            case "adm.tax.ptype" -> {
                TxType t;
                try { t = TxType.valueOf(arg(g, "type")); } catch (IllegalArgumentException e) { throw new EconomyException("BAD_ARG", "Type invalide."); }
                if (!TaxManager.SELECTABLE_PERSONAL_TYPES.contains(t)) throw new EconomyException("BAD_ARG", "Type non sélectionnable.");
                Set<TxType> set = EnumSet.noneOf(TxType.class);
                set.addAll(eco.tax.personalIncomeTypes().join());
                if (!set.remove(t)) set.add(t);
                eco.tax.setPersonalIncomeTypes(a, set).join();
                yield "Revenus personnels imposables mis à jour.";
            }
            case "adm.tax.period" -> { eco.tax.setPeriodMinutes(a, intArg(arg(g, "f_period"), "Fréquence")).join(); yield "Fréquence des taxes modifiée."; }
            case "adm.tax.exempt", "adm.tax.unexempt" -> {
                boolean on = action.equals("adm.tax.exempt");
                String who = arg(g, "who");
                if (who.equals("player")) {
                    String id = player(a, arg(g, "f_subject")).uuid().toString();
                    eco.tax.setExemption(a, "PLAYER", id, TaxKind.PERSONAL_INCOME, on).join();
                    eco.tax.setExemption(a, "PLAYER", id, TaxKind.SALARY, on).join();
                } else if (who.equals("company")) {
                    eco.tax.setExemption(a, "COMPANY", Long.toString(companyByName(arg(g, "f_subject")).id()), TaxKind.BUSINESS_INCOME, on).join();
                } else throw new EconomyException("BAD_ARG", "Cible invalide.");
                yield on ? "Exonération accordée." : "Exonération levée.";
            }
            case "adm.tax.waive" -> { eco.tax.waive(a, lng(g, "d"), arg(g, "f_reason")).join(); yield "Déclaration exonérée."; }

            // --- administration : tresor royal
            case "adm.spend" -> royalSpend(a, g);
            case "adm.revenue" -> royalRevenue(a, g);

            // --- administration : parametres
            case "adm.limits" -> {
                eco.announcements.setLimits(a, new AnnouncementManager.Limits(intArg(arg(g, "f_l_title"), "Titre"), intArg(arg(g, "f_l_body"), "Description"),
                        intArg(arg(g, "f_l_hour"), "Par heure"), intArg(arg(g, "f_l_cool"), "Délai"), intArg(arg(g, "f_l_active"), "Actives"))).join();
                yield "Limites enregistrées (effet immédiat).";
            }
            case "adm.zone" -> { eco.admin.setTimeZone(a, arg(g, "f_zone")).join(); zoneAt = 0; yield "Fuseau horaire modifié."; }
            case "adm.backup.interval" -> { eco.admin.setBackupInterval(a, intArg(arg(g, "f_backup"), "Intervalle")).join(); yield "Intervalle de sauvegarde modifié."; }
            case "adm.backup.now" -> { eco.db.backup("manual", EconomyScheduler.BACKUP_KEEP).join(); eco.admin.logAction(a, "BACKUP", "manual").join(); yield "Sauvegarde effectuée."; }
            case "adm.verify" -> {
                List<String> problems = eco.transactions.verifyBalances().join();
                yield problems.isEmpty() ? "Tous les soldes sont cohérents avec le grand livre." : "ANOMALIES : " + clip(String.join(" ; ", problems), 300);
            }
            case "open" -> null;
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        };
    }

    private TaxKind kind(Map<String, String> g) {
        try { return TaxKind.valueOf(arg(g, "kind")); } catch (IllegalArgumentException e) { throw new EconomyException("BAD_ARG", "Taxe inconnue."); }
    }

    private TaxRate latest(Actor a, TaxKind k) {
        return eco.tax.latestRates(a).join().stream().filter(r -> r.kind() == k).findFirst().orElse(null);
    }

    private static TaxBase defaultBase(TaxKind k) {
        return switch (k) { case BUSINESS_INCOME -> TaxBase.PROFIT; case PERSONAL_INCOME -> TaxBase.SELECTED_INCOME; case SALARY -> TaxBase.SALARY; };
    }

    // ------------------------------------------------------------------ argent physique

    /** Retire les pieces, credite le compte ; en cas d'echec ou de rejeu, les pieces sont rendues. */
    /** Le banquier rachete les pieces academiques de son inventaire : elles sont retirees puis la banque est creditee. */
    private String academyCoinBuyback(Actor a, Map<String, String> g) {
        if (!eco.academyCoins.canBuy(a).join()) throw new EconomyException("FORBIDDEN", "Réservé aux banquiers (droit « Ouvrir les comptes » ou « Gérer les finances »).");
        Integer taken = cash.onServer(() -> {
            int n = Math.min(cash.countItem(a.id(), AcademyCoinManager.ITEM), AcademyCoinManager.MAX_PER_BUYBACK);
            return n <= 0 ? 0 : cash.removeItem(a.id(), AcademyCoinManager.ITEM, n);
        });
        int n = taken == null ? 0 : taken;
        if (n <= 0) throw new EconomyException("NO_COINS", "Vous n'avez aucune pièce académique dans votre inventaire.");
        long paid;
        try { paid = eco.academyCoins.buyback(a, n, txId(a, g, "bank.acadcoins")).join(); }
        catch (RuntimeException e) { cash.onServer(() -> cash.giveItem(a.id(), AcademyCoinManager.ITEM, n)); throw e; }
        if (paid == 0) { cash.onServer(() -> cash.giveItem(a.id(), AcademyCoinManager.ITEM, n)); return "Rachat déjà enregistré."; }
        return n + " pièce" + (n > 1 ? "s" : "") + " académique" + (n > 1 ? "s" : "") + " rachetée" + (n > 1 ? "s" : "") + " : " + money(paid) + " versés à la banque.";
    }

    private String cashDeposit(Actor a, Map<String, String> g) {
        long amt = amount(arg(g, "f_amount"));
        CoinMath.Plan plan = takeCoins(a, amt);
        TxResult r;
        try { r = eco.bank.deposit(a, txId(a, g, "bank.deposit"), amt).join(); }
        catch (RuntimeException e) { returnCoins(a, plan.remove()); throw e; }
        if (r.replayed()) { returnCoins(a, plan.remove()); return "Opération déjà enregistrée."; }
        if (plan.change() > 0) returnCoins(a, Coins.breakdown(plan.change()));
        return "Dépôt de " + money(amt) + " effectué" + (plan.change() > 0 ? " (monnaie rendue : " + money(plan.change()) + ")." : ".");
    }

    private String cashWithdraw(Actor a, Map<String, String> g) {
        long amt = amount(arg(g, "f_amount"));
        TxResult r = eco.bank.withdraw(a, txId(a, g, "bank.withdraw"), amt).join();
        if (r.replayed()) return "Opération déjà enregistrée.";
        if (!giveCoins(a, Coins.breakdown(amt))) {
            eco.bank.deposit(a, UUID.randomUUID(), amt).join(); // compensation : le joueur n'est plus connecte
            throw new EconomyException("OFFLINE", "Retrait annulé : joueur indisponible.");
        }
        return "Retrait de " + money(amt) + " en pièces effectué.";
    }

    private CoinMath.Plan takeCoins(Actor a, long amt) {
        CoinMath.Plan plan = cash.onServer(() -> {
            CoinMath.Plan p = CoinMath.plan(cash.countCoins(a.id()), amt);
            if (p != null) cash.removeCoins(a.id(), p.remove());
            return p;
        });
        if (plan == null) throw new EconomyException("NO_COINS", "Vous n'avez pas assez de pièces sur vous.");
        return plan;
    }

    private void returnCoins(Actor a, long[] counts) { cash.onServer(() -> cash.giveCoins(a.id(), counts)); }

    private boolean giveCoins(Actor a, long[] counts) { return Boolean.TRUE.equals(cash.onServer(() -> cash.giveCoins(a.id(), counts))); }

    private String royalSpend(Actor a, Map<String, String> g) {
        long amt = amount(arg(g, "f_amount"));
        String reason = arg(g, "f_reason");
        UUID tx = txId(a, g, "adm.spend");
        if (arg(g, "to").equals("cash")) {
            TxResult r = eco.treasury.spend(a, tx, AccountRef.cash(), amt, reason).join();
            if (r.replayed()) return "Opération déjà enregistrée.";
            if (!giveCoins(a, Coins.breakdown(amt))) {
                eco.treasury.addRevenue(a, UUID.randomUUID(), amt, "Annulation retrait en espèces").join();
                throw new EconomyException("OFFLINE", "Retrait annulé : joueur indisponible.");
            }
            return "Retrait royal de " + money(amt) + " en pièces.";
        }
        TxResult r = eco.treasury.spend(a, tx, recipient(a, arg(g, "f_target")), amt, reason).join();
        return r.replayed() ? "Opération déjà enregistrée." : "Dépense royale de " + money(amt) + " effectuée.";
    }

    private String royalRevenue(Actor a, Map<String, String> g) {
        long amt = amount(arg(g, "f_amount"));
        CoinMath.Plan plan = takeCoins(a, amt);
        TxResult r;
        try { r = eco.treasury.addRevenue(a, txId(a, g, "adm.revenue"), amt, arg(g, "f_reason")).join(); }
        catch (RuntimeException e) { returnCoins(a, plan.remove()); throw e; }
        if (r.replayed()) { returnCoins(a, plan.remove()); return "Opération déjà enregistrée."; }
        if (plan.change() > 0) returnCoins(a, Coins.breakdown(plan.change()));
        return "Revenu de " + money(amt) + " versé au trésor royal.";
    }

    // ================================================================== académie (emblème ACA)

    /** Objet donné par /professeur et déposé par l'élève dans son panneau de compétences (100 parchemins = 1 point). */
    public static final String PARCHEMIN_ITEM = "citizencompetences:parchemin_academie";

    // ------------------------------------------------------------------ journal (mod Citizen Journal)

    /** Le journal de l'entreprise, si l'acteur en est membre (ou admin) ; manager = patron, gérant ou admin. */
    private record JouCtx(Company c, boolean manager) { }

    private JouCtx journal(Actor a, long cid) {
        Company c = eco.companies.get(a, cid).join();
        Member me = self(a, cid);
        if (!"JOU".equals(c.emblem())) throw new EconomyException("NOT_JOURNAL", "Cette entreprise n'est pas un journal (emblème JOU).");
        if (me == null && !a.admin()) throw new EconomyException("FORBIDDEN", "Réservé aux membres du journal.");
        boolean manager = a.admin() || me.role() == CompanyRole.OWNER || me.role() == CompanyRole.MANAGER;
        return new JouCtx(c, manager);
    }

    private static String statutArticle(String s) {
        return switch (s) {
            case "PUBLIE" -> "publié";
            case "PROPOSE" -> "proposé";
            default -> "brouillon";
        };
    }

    private ViewBuilder vJournal(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        String ids = Long.toString(cid);
        JouCtx j = journal(a, cid);
        ViewBuilder b = vb("jou", "Journal — " + j.c().name(), args);
        b.button(ViewBuilder.nav("Retour", "company", "id", ids)).button(b.act("Nouvel article", "jou.new"));
        List<String[]> list;
        try { list = JournalWeb.articles(cid); }
        catch (IllegalStateException e) { b.r(e.getMessage()); return b; }
        long proposes = list.stream().filter(r -> "PROPOSE".equals(r[3])).count();
        long publies = list.stream().filter(r -> "PUBLIE".equals(r[3])).count();
        long gains = list.stream().mapToLong(r -> Long.parseLong(r[8])).sum();
        b.g(publies + " article(s) publié(s) · " + proposes + " en attente de publication · " + money(gains) + " gagnés grâce aux réactions Discord");
        b.m("Écrivez ici ou en jeu (Rédaction du journal) : un article commencé d'un côté se continue de l'autre.");
        if (list.isEmpty()) b.m("Aucun article pour l'instant.");
        for (String st : List.of("PROPOSE", "BROUILLON", "PUBLIE")) {
            List<String[]> part = list.stream().filter(r -> st.equals(r[3])).toList();
            if (part.isEmpty()) continue;
            b.h(switch (st) { case "PROPOSE" -> "À publier"; case "BROUILLON" -> "Brouillons"; default -> "Publiés"; });
            for (String[] r : part) {
                String title = r[1].isBlank() ? "(sans titre)" : r[1];
                List<View.Btn> btns = new ArrayList<>();
                btns.add(ViewBuilder.nav("Lire", "jou_art", "id", ids, "art", r[0]));
                if (!"PUBLIE".equals(st)) btns.add(ViewBuilder.nav("Modifier", "jou_edit", "id", ids, "art", r[0]));
                if (!"PUBLIE".equals(st) && j.manager()) btns.add(ViewBuilder.confirm(b.act("Publier", "jou.publish", "art", r[0]), "Publier « " + clip(title, 40) + " » en jeu et sur Discord ?"));
                if ("PROPOSE".equals(st)) btns.add(b.act("Brouillon", "jou.draft", "art", r[0]));
                boolean canDelete = j.manager() || (!"PUBLIE".equals(st) && r[4].equals(a.name()));
                if (canDelete) btns.add(ViewBuilder.confirm(b.act("Supprimer", "jou.delete", "art", r[0]), "Supprimer définitivement « " + clip(title, 40) + " » ?"));
                String info = "PUBLIE".equals(st)
                        ? date(Long.parseLong(r[6])) + " · " + r[7] + " réaction(s) · " + money(Long.parseLong(r[8])) + (r[9].isBlank() ? "" : " · Discord : " + clip(r[9], 40))
                        : "modifié " + date(Long.parseLong(r[5]));
                b.line(clip(title, 48) + "  [" + r[2] + "]  par " + r[4] + "  · " + info, "PUBLIE".equals(st) ? "n" : ("PROPOSE".equals(st) ? "g" : "m"), btns.toArray(View.Btn[]::new));
            }
        }
        return b;
    }

    private ViewBuilder vJournalArticle(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long art = lng(args, "art");
        String ids = Long.toString(cid);
        JouCtx j = journal(a, cid);
        ViewBuilder b = vb("jou_art", "Article — " + j.c().name(), args);
        b.button(ViewBuilder.nav("Retour", "jou", "id", ids));
        List<String[]> rows;
        try { rows = JournalWeb.article(cid, art); }
        catch (IllegalStateException e) { b.r(e.getMessage()); return b; }
        String[] head = rows.get(0);
        b.h(head[0].isBlank() ? "(sans titre)" : head[0]);
        if (!head[1].isBlank()) b.m(head[1]);
        b.g(head[2] + " · par " + head[3] + " · " + statutArticle(head[4]));
        b.blank();
        for (int i = 1; i < rows.size(); i++) {
            String[] r = rows.get(i);
            switch (r[0]) {
                case "IMAGE" -> {
                    if (web(args) && r.length > 4 && !r[4].isBlank()) b.line(cid + ":" + r[4], "img");
                    b.m(r.length > 4 && !r[4].isBlank() ? (r[1].isBlank() ? "[Image]" : r[1]) : "[Image à ajouter]" + (r[1].isBlank() ? "" : " " + r[1]));
                }
                case "INTERVIEW" -> {
                    if (!r[1].isBlank()) b.g("— " + r[1]);
                    if (!r[3].isBlank()) b.n((r[2].isBlank() ? "" : r[2] + " : ") + r[3]);
                }
                default -> { for (String para : r[1].split("\n")) if (!para.isBlank()) b.n(para); }
            }
        }
        if (!"PUBLIE".equals(head[4])) b.button(ViewBuilder.nav("Modifier", "jou_edit", "id", ids, "art", Long.toString(art)));
        if (!"PUBLIE".equals(head[4]) && j.manager())
            b.button(ViewBuilder.confirm(b.act("Publier", "jou.publish"), "Publier cet article en jeu et sur Discord ?"));
        if ("PROPOSE".equals(head[4])) b.button(b.act("Remettre en brouillon", "jou.draft"));
        return b;
    }

    /** Écran ouvert depuis le panneau web (images et envoi de fichiers). */
    private static boolean web(Map<String, String> args) { return "1".equals(args.get("_web")); }

    private static String typeBloc(String t) {
        return switch (t) { case "IMAGE" -> "Image"; case "INTERVIEW" -> "Interview"; default -> "Paragraphe"; };
    }

    private ViewBuilder vJournalEdit(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long art = lng(args, "art");
        String ids = Long.toString(cid), arts = Long.toString(art);
        JouCtx j = journal(a, cid);
        ViewBuilder b = vb("jou_edit", "Rédaction — " + j.c().name(), args);
        b.button(ViewBuilder.nav("Retour", "jou", "id", ids));
        List<String[]> rows;
        try { rows = JournalWeb.article(cid, art); }
        catch (IllegalStateException e) { b.r(e.getMessage()); return b; }
        String[] head = rows.get(0);
        if ("PUBLIE".equals(head[4])) {
            b.r("Cet article est publié : il ne se modifie plus (supprimez-le puis republiez).");
            b.button(ViewBuilder.nav("Lire", "jou_art", "id", ids, "art", arts));
            return b;
        }
        b.g("Statut : " + statutArticle(head[4]) + " · par " + head[3]);
        b.m("Rubriques : Actualité, Interview, Enquête, Chronique, Annonce, Économie, Culture, Aventure.");
        b.h("Contenu (" + (rows.size() - 1) + " bloc(s), 16 au maximum)");
        if (rows.size() == 1) b.m("Aucun bloc : ajoutez un paragraphe, une interview ou une image.");
        for (int i = 1; i < rows.size(); i++) {
            String[] r = rows.get(i);
            String idx = Integer.toString(i - 1);
            String apercu = switch (r[0]) {
                case "IMAGE" -> (r.length > 4 && !r[4].isBlank() ? "image" : "pas encore d'image") + (r[1].isBlank() ? "" : " · " + r[1]);
                case "INTERVIEW" -> (r[1].isBlank() ? "(question vide)" : r[1]) + (r[2].isBlank() ? "" : " — " + r[2]);
                default -> r[1].isBlank() ? "(vide)" : r[1].replace('\n', ' ');
            };
            b.line(i + ". " + typeBloc(r[0]) + " : " + clip(apercu, 70), r[1].isBlank() && (r.length < 5 || r[4].isBlank()) && r[3].isBlank() ? "m" : "n",
                    ViewBuilder.nav("Modifier", "jou_block", "id", ids, "art", arts, "idx", idx),
                    b.act("↑", "jou.up", "idx", idx), b.act("↓", "jou.down", "idx", idx),
                    ViewBuilder.confirm(b.act("Supprimer", "jou.rmblock", "idx", idx), "Supprimer le bloc " + i + " ?"));
        }
        b.field("f_title", "Titre", args.getOrDefault("f_title", head[0]), 80).field("f_sub", "Sous-titre", args.getOrDefault("f_sub", head[1]), 160).field("f_cat", "Rubrique", args.getOrDefault("f_cat", head[2]), 30);
        b.button(b.act("Enregistrer", "jou.meta"))
                .button(b.act("+ Paragraphe", "jou.add", "type", "TEXTE"))
                .button(b.act("+ Interview", "jou.add", "type", "INTERVIEW"))
                .button(b.act("+ Image", "jou.add", "type", "IMAGE"))
                .button(ViewBuilder.nav("Aperçu", "jou_art", "id", ids, "art", arts));
        if (j.manager()) b.button(ViewBuilder.confirm(b.act("Publier", "jou.publish"), "Publier cet article en jeu et sur Discord ?"));
        else if (!"PROPOSE".equals(head[4])) b.button(b.act("Proposer au patron", "jou.propose"));
        b.button(ViewBuilder.confirm(b.act("Supprimer l'article", "jou.delete"), "Supprimer définitivement cet article ?"));
        return b;
    }

    private ViewBuilder vJournalBlock(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        long art = lng(args, "art");
        int idx = (int) lng(args, "idx");
        String ids = Long.toString(cid), arts = Long.toString(art);
        JouCtx j = journal(a, cid);
        ViewBuilder b = vb("jou_block", "Bloc " + (idx + 1) + " — " + j.c().name(), args);
        b.button(ViewBuilder.nav("Retour", "jou_edit", "id", ids, "art", arts));
        List<String[]> rows;
        try { rows = JournalWeb.article(cid, art); }
        catch (IllegalStateException e) { b.r(e.getMessage()); return b; }
        if (idx < 0 || idx + 1 >= rows.size()) { b.r("Bloc introuvable."); return b; }
        String[] r = rows.get(idx + 1);
        b.h(typeBloc(r[0]) + " — article « " + clip(rows.get(0)[0].isBlank() ? "sans titre" : rows.get(0)[0], 50) + " »");
        switch (r[0]) {
            case "IMAGE" -> {
                boolean has = r.length > 4 && !r[4].isBlank();
                if (web(args)) {
                    if (has) b.line(cid + ":" + r[4], "img"); else b.m("Pas encore d'image.");
                    b.m("PNG ou JPG, 10 Mo au maximum ; l'image est réduite à 1024 × 1400 pixels.");
                    b.field("file_image", has ? "Remplacer l'image" : "Choisir une image", cid + ":" + art + ":" + idx, 0);
                } else {
                    b.m(has ? "Image en place." : "Pas encore d'image : importez-la depuis le site ou la Rédaction du journal.");
                }
                b.field("f_text", "Légende", args.getOrDefault("f_text", r[1]), 120);
            }
            case "INTERVIEW" -> b.field("f_text", "Question", args.getOrDefault("f_text", r[1]), 200)
                    .field("f_who", "Personne interviewée", args.getOrDefault("f_who", r[2]), 40)
                    .field("f_answer", "Réponse", args.getOrDefault("f_answer", r[3]), 1500);
            default -> b.field("f_text", "Paragraphe", args.getOrDefault("f_text", r[1]), 1500);
        }
        b.button(b.act("Enregistrer", "jou.block"));
        return b;
    }

    private String journalAction(Actor a, String action, Map<String, String> g) {
        long cid = lng(g, "id");
        JouCtx j = journal(a, cid);
        String by = a.isCouncil() ? "Conseil royal" : rp(a.id());
        UUID byId = a.isCouncil() ? null : a.id();
        try {
            if (action.equals("jou.new")) {
                long art = JournalWeb.creer(cid, j.c().name(), a.isCouncil() ? "Conseil royal" : a.name(), byId);
                g.put("art", Long.toString(art));
                g.put("_go", "jou_edit");
                return "Nouvel article créé : donnez-lui un titre puis ajoutez le contenu.";
            }
            long art = lng(g, "art");
            // depuis l'editeur, le titre saisi est enregistre avec l'action (rien n'est perdu en ajoutant un bloc)
            if (g.containsKey("f_title") && !action.equals("jou.delete") && !action.equals("jou.meta"))
                JournalWeb.modifier(cid, art, "meta", Map.of("titre", arg(g, "f_title"), "sous_titre", arg(g, "f_sub"), "rubrique", arg(g, "f_cat")));
            return switch (action) {
                case "jou.meta" -> JournalWeb.modifier(cid, art, "meta", Map.of("titre", arg(g, "f_title"), "sous_titre", arg(g, "f_sub"), "rubrique", arg(g, "f_cat")));
                case "jou.add" -> {
                    String msg = JournalWeb.modifier(cid, art, "ajouter", Map.of("type", arg(g, "type")));
                    g.put("idx", Integer.toString(JournalWeb.article(cid, art).size() - 2));
                    g.put("_go", "jou_block");
                    yield msg;
                }
                case "jou.block" -> {
                    String msg = JournalWeb.modifier(cid, art, "bloc", Map.of("index", arg(g, "idx"), "texte", arg(g, "f_text"), "qui", arg(g, "f_who"), "reponse", arg(g, "f_answer")));
                    g.put("_go", "jou_edit");
                    yield msg;
                }
                case "jou.up" -> JournalWeb.modifier(cid, art, "monter", Map.of("index", arg(g, "idx")));
                case "jou.down" -> JournalWeb.modifier(cid, art, "descendre", Map.of("index", arg(g, "idx")));
                case "jou.rmblock" -> JournalWeb.modifier(cid, art, "retirer", Map.of("index", arg(g, "idx")));
                case "jou.propose" -> {
                    String msg = JournalWeb.modifier(cid, art, "proposer", Map.of());
                    g.put("_go", "jou");
                    yield msg;
                }
                case "jou.publish" -> {
                    String msg = JournalWeb.action(cid, art, "publier", by, byId, j.manager());
                    if ("jou_edit".equals(g.get("_v"))) g.put("_go", "jou");
                    yield msg;
                }
                case "jou.draft" -> JournalWeb.action(cid, art, "brouillon", by, byId, j.manager());
                default -> {
                    String msg = JournalWeb.action(cid, art, "supprimer", by, byId, j.manager());
                    g.put("_go", "jou");
                    yield msg;
                }
            };
        } catch (IllegalStateException e) {
            throw new EconomyException("JOURNAL", e.getMessage());
        }
    }

    /** Image envoyée depuis le panneau web pour un bloc image ; renvoie l'écran du bloc. */
    public View journalUpload(Actor a, long cid, long art, int idx, byte[] data) {
        Map<String, String> args = new LinkedHashMap<>();
        args.put("id", Long.toString(cid)); args.put("art", Long.toString(art)); args.put("idx", Integer.toString(idx)); args.put("_web", "1");
        String msg, kind;
        try {
            rateLimit(a);
            journal(a, cid);
            msg = JournalWeb.image(cid, art, idx, data);
            kind = "ok";
        } catch (Throwable t) {
            Throwable u = EconomyException.unwrap(t);
            msg = u instanceof EconomyException || u instanceof IllegalStateException ? u.getMessage() : "Erreur interne (voir les journaux du serveur).";
            kind = "err";
        }
        try { return render(a, "jou_block", args, msg, kind); }
        catch (Throwable t) { return render(a, "companies", Map.of(), msg, "err"); }
    }

    /** PNG d'une image du journal pour le panneau web, null si l'acteur n'y a pas accès. */
    public byte[] journalImage(Actor a, long cid, String imageId) {
        try { journal(a, cid); return JournalWeb.imageData(cid, imageId); }
        catch (RuntimeException e) { return null; }
    }

    private ViewBuilder vAcademies(Actor a, Map<String, String> args) {
        List<Company> list = eco.academy.academiesOf(a).join();
        ViewBuilder b = vb("academy", "Académie", args);
        if (list.isEmpty()) {
            b.r("Réservé aux employés d'une Académie (entreprise à l'emblème ACA).");
        } else {
            b.h("Vos Académies");
            for (Company c : list) b.g(c.name() + "  (" + c.matricule() + ")", ViewBuilder.nav("Ouvrir", "acad", "id", Long.toString(c.id())));
        }
        b.button(ViewBuilder.nav("Retour", "main"));
        return b;
    }

    private ViewBuilder vAcademy(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        List<AcademyManager.House> houses = eco.academy.houses(a, cid).join();
        List<AcademyManager.Student> students = eco.academy.students(a, cid).join();
        ViewBuilder b = vb("acad", "Académie — " + c.name(), args);

        b.h("Maisons (" + houses.size() + "/" + AcademyManager.MAX_HOUSES + ") — classement");
        if (houses.isEmpty()) b.m("Aucune maison : créez-en une avec les champs ci-dessous (3 au maximum).");
        int rank = 1;
        for (AcademyManager.House h : houses) {
            long count = students.stream().filter(s -> s.houseId() != null && s.houseId() == h.id()).count();
            b.g(rank++ + ". " + h.name() + " — " + h.points() + " pts · " + count + " élève(s) · " + h.color(),
                    ViewBuilder.confirm(b.act("Supprimer", "acad.house.delete", "h", Long.toString(h.id())),
                            "Supprimer la maison « " + h.name() + " » ? Ses élèves n'auront plus de maison."));
        }

        b.h("Élèves (" + students.size() + ")");
        b.m("Chaque élève reçoit 1 pièce académique par heure de jeu ; la banque la lui rachète " + money(AcademyCoinManager.STUDENT_PRICE) + ".");
        if (students.isEmpty()) b.m("Aucun élève : ajoutez-en avec le champ « Élève ».");
        Map<Long, String> names = new HashMap<>();
        for (AcademyManager.House h : houses) names.put(h.id(), h.name());
        for (AcademyManager.Student s : students) {
            String pid = s.player().toString();
            String house = s.houseId() == null ? "sans maison" : names.getOrDefault(s.houseId(), "?");
            b.n(rp(s.player()) + " — " + house + " · " + s.points() + " pts · " + s.parchemins() + " parchemin(s)",
                    b.act("Maison", "acad.student.house", "p", pid),
                    b.act("Points", "acad.points", "p", pid),
                    b.act("Parchemins", "acad.parch", "p", pid),
                    ViewBuilder.confirm(b.act("Retirer", "acad.student.remove", "p", pid), "Retirer cet élève de l'Académie ?"));
        }
        b.m("Les boutons des élèves utilisent les champs ci-dessous. Les points vont à la maison de l'élève et sont annoncés à tout le serveur.");

        String who = hibou.available() ? "nom RP ou n° de hibou" : "nom RP";
        b.field("f_student", "Élève à ajouter (" + who + ")", "", 32);
        b.field("f_house", "Maison (nom exact, vide = aucune)", "", 24);
        b.field("f_points", "Points de maison (négatif pour retirer)", "", 6);
        b.field("f_reason", "Raison des points", "", 120);
        b.field("f_names", "Plusieurs élèves (noms séparés par des virgules)", "", 200);
        b.field("f_qty", "Parchemins à donner (100 = 1 point de compétence)", "1", 4);
        if (houses.size() < AcademyManager.MAX_HOUSES) {
            b.field("f_hname", "Nom de la nouvelle maison", "", 24);
            b.field("f_hcolor", "Couleur de la maison (#RRGGBB, facultatif)", "", 7);
        }

        b.button(ViewBuilder.nav("Retour", "academy"));
        b.button(b.act("Ajouter l'élève", "acad.student.add"));
        b.button(b.act("Points à plusieurs élèves", "acad.points.multi"));
        if (houses.size() < AcademyManager.MAX_HOUSES) b.button(b.act("Créer une maison", "acad.house.create"));
        b.button(ViewBuilder.nav("Historique", "acad_log", "id", Long.toString(cid)));
        return b;
    }

    private ViewBuilder vAcademyLog(Actor a, Map<String, String> args) {
        long cid = lng(args, "id");
        Company c = eco.companies.get(a, cid).join();
        ViewBuilder b = vb("acad_log", "Historique — " + c.name(), args);
        Map<Long, String> names = new HashMap<>();
        for (AcademyManager.House h : eco.academy.houses(a, cid).join()) names.put(h.id(), h.name());
        List<AcademyManager.LogLine> lines = eco.academy.log(a, cid, 60).join();
        if (lines.isEmpty()) b.m("Rien pour l'instant.");
        for (AcademyManager.LogLine l : lines) {
            String student = l.student() == null ? "" : rp(l.student());
            String house = l.houseId() == null ? "" : names.getOrDefault(l.houseId(), "maison supprimée");
            String text = switch (l.kind()) {
                case "POINTS" -> (l.amount() > 0 ? "+" : "") + l.amount() + " pts " + house + " — " + student + " — " + clip(l.reason(), 50);
                case "PARCHEMINS" -> l.amount() + " parchemin(s) à " + student;
                case "STUDENT_ADDED" -> student + " devient élève";
                case "STUDENT_REMOVED" -> student + " quitte l'Académie";
                case "STUDENT_HOUSE" -> student + " → maison " + l.reason();
                case "HOUSE_CREATED" -> "Maison créée : " + l.reason();
                case "HOUSE_DELETED" -> "Maison supprimée : " + l.reason();
                default -> l.kind();
            };
            b.line(date(l.at()) + "  " + text + "  (par " + rp(l.actor()) + ")", l.amount() < 0 ? "r" : "n");
        }
        b.button(ViewBuilder.nav("Retour", "acad", "id", Long.toString(cid)));
        return b;
    }

    private String academyAction(Actor a, String action, Map<String, String> g) {
        long cid = lng(g, "id");
        switch (action) {
            case "acad.house.create" -> {
                String name = arg(g, "f_hname");
                eco.academy.createHouse(a, cid, name, arg(g, "f_hcolor")).join();
                return "Maison « " + name + " » créée.";
            }
            case "acad.house.delete" -> {
                eco.academy.deleteHouse(a, cid, lng(g, "h")).join();
                return "Maison supprimée.";
            }
            case "acad.student.add" -> {
                PlayerManager.PlayerRef p = player(a, arg(g, "f_student"));
                eco.academy.addStudent(a, cid, p.uuid(), p.name()).join();
                return rp(p) + " est maintenant élève de l'Académie.";
            }
            case "acad.student.remove" -> {
                eco.academy.removeStudent(a, cid, uuid(g, "p")).join();
                return "Élève retiré de l'Académie.";
            }
            case "acad.student.house" -> {
                String h = arg(g, "f_house");
                Long houseId = h.isEmpty() ? null : eco.academy.houseByName(a, cid, h).join().id();
                String label = eco.academy.setHouse(a, cid, uuid(g, "p"), houseId).join();
                return rp(uuid(g, "p")) + " : maison " + label + ".";
            }
            case "acad.points" -> {
                return award(a, cid, List.of(uuid(g, "p")), g);
            }
            case "acad.points.multi" -> {
                List<UUID> list = new ArrayList<>();
                for (String raw : arg(g, "f_names").split("[,;]")) {
                    if (raw.isBlank()) continue;
                    list.add(player(a, raw.trim()).uuid());
                }
                if (list.isEmpty()) throw new EconomyException("NO_STUDENT", "Écrivez les noms des élèves, séparés par des virgules.");
                return award(a, cid, list, g);
            }
            case "acad.parch" -> {
                UUID p = uuid(g, "p");
                int qty = intArg(arg(g, "f_qty").isEmpty() ? "1" : arg(g, "f_qty"), "Parchemins");
                if (qty < 1 || qty > AcademyManager.MAX_PARCHEMINS)
                    throw new EconomyException("BAD_QTY", "Entre 1 et " + AcademyManager.MAX_PARCHEMINS + " parchemins.");
                return giveParchemins(a, cid, p, qty);
            }
            default -> throw new EconomyException("BAD_ACTION", "Action inconnue.");
        }
    }

    private String award(Actor a, long cid, List<UUID> players, Map<String, String> g) {
        String raw = arg(g, "f_points");
        long pts;
        try { pts = Long.parseLong(raw.replace("+", "").trim()); }
        catch (NumberFormatException e) { throw new EconomyException("BAD_POINTS", "Points de maison : écrivez un nombre (ex : 10 ou -5)."); }
        List<AcademyManager.Award> awards = eco.academy.award(a, cid, players, pts, arg(g, "f_reason")).join();
        StringBuilder sb = new StringBuilder();
        for (AcademyManager.Award w : awards) {
            List<String> names = new ArrayList<>();
            for (UUID u : w.students()) names.add(rp(u));
            broadcaster.housePoints(w.academy(), w.house(), w.color(), w.amount(), w.reason(), names);
            if (sb.length() > 0) sb.append(" ");
            sb.append(w.house()).append(" : ").append(w.amount() > 0 ? "+" : "").append(w.amount()).append(" pts.");
        }
        return sb.toString();
    }

    /** Donne les parchemins (l'élève doit être connecté) puis les enregistre au suivi de l'élève. */
    public String giveParchemins(Actor a, long cid, UUID student, int qty) {
        boolean known = cash.onServer(() -> cash.itemExists(PARCHEMIN_ITEM));
        if (!known) throw new EconomyException("NO_ITEM", "Les parchemins demandent le mod Citizen Compétences sur le serveur.");
        eco.academy.requireStudent(a, cid, student).join(); // droits du professeur + c'est bien un élève
        boolean given = cash.onServer(() -> cash.giveItem(student, PARCHEMIN_ITEM, qty));
        if (!given) throw new EconomyException("OFFLINE", "L'élève doit être connecté pour recevoir ses parchemins.");
        eco.academy.recordParchemins(a, cid, student, qty).join();
        return qty + " parchemin(s) remis à " + rp(student) + ".";
    }
}
