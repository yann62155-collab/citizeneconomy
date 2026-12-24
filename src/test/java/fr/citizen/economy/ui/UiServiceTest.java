package fr.citizen.economy.ui;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;
import fr.citizen.economy.service.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;

class UiServiceTest {
    /** Inventaire en memoire. */
    static final class FakeCash implements CashPlatform {
        final Map<UUID, long[]> inv = new HashMap<>();
        boolean online = true;
        public <T> T onServer(Supplier<T> t) { return t.get(); }
        public long[] countCoins(UUID p) { return inv.computeIfAbsent(p, k -> new long[4]).clone(); }
        public void removeCoins(UUID p, long[] c) { long[] h = inv.computeIfAbsent(p, k -> new long[4]); for (int i = 0; i < 4; i++) h[i] -= c[i]; }
        public boolean giveCoins(UUID p, long[] c) { if (!online) return false; long[] h = inv.computeIfAbsent(p, k -> new long[4]); for (int i = 0; i < 4; i++) h[i] += c[i]; return true; }
        long value(UUID p) { return Coins.total(inv.computeIfAbsent(p, k -> new long[4])); }
        void set(UUID p, long amount) { inv.put(p, Coins.breakdown(amount)); }
    }

    @TempDir Path tmp;
    Database db;
    Economy eco;
    FakeCash cash;
    UiService ui;
    long now = 1_700_000_000_000L;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor alice = new Actor(UUID.randomUUID(), "Alice", false);
    final Actor bob = new Actor(UUID.randomUUID(), "Bob", false);

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        cash = new FakeCash();
        ui = new UiService(eco, cash, () -> now);
        for (Actor a : List.of(admin, alice, bob)) eco.players.touch(a).join();
        // les joueurs se designent par leur nom RP (recensement), jamais par leur pseudo
        eco.census.adminSet(admin, alice.id(), "Alice", "Martin", "30", "").join();
        eco.census.adminSet(admin, bob.id(), "Bob", "Durand", "28", "").join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    Map<String, String> m(String... kv) {
        Map<String, String> r = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) r.put(kv[i], kv[i + 1]);
        return r;
    }

    View act(Actor a, String action, String... kv) {
        now += 1500; // evite la limitation de debit
        return ui.handle(a, action, m(kv));
    }

    long bal(Actor a) { return eco.bank.personalBalance(a).join(); }

    @Test
    void depositWithChangeThenReplayIsRefunded() {
        cash.set(alice.id(), 100); // une piece d'or
        View v = act(alice, "bank.deposit", "f_amount", "30", "_n", "n1", "_v", "bank");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(30, bal(alice));
        assertEquals(70, cash.value(alice.id()));
        // double clic : meme jeton -> aucune deuxieme operation, pieces conservees
        View v2 = act(alice, "bank.deposit", "f_amount", "30", "_n", "n1", "_v", "bank");
        assertEquals(30, bal(alice));
        assertEquals(70, cash.value(alice.id()));
        assertTrue(v2.message().contains("déjà"), v2.message());
    }

    @Test
    void depositWithoutEnoughCoinsFails() {
        cash.set(alice.id(), 5);
        View v = act(alice, "bank.deposit", "f_amount", "30", "_n", "x", "_v", "bank");
        assertEquals("err", v.kind());
        assertEquals(0, bal(alice));
        assertEquals(5, cash.value(alice.id()));
    }

    @Test
    void invalidAmountsRejected() {
        cash.set(alice.id(), 500);
        for (String bad : List.of("0", "-5", "abc", "1.5", "", "99999999999999999999")) {
            View v = act(alice, "bank.deposit", "f_amount", bad, "_v", "bank");
            assertEquals("err", v.kind(), bad);
        }
        assertEquals(0, bal(alice));
        assertEquals(500, cash.value(alice.id()));
    }

    @Test
    void withdrawGivesCoinsAndCompensatesWhenOffline() {
        cash.set(alice.id(), 250);
        act(alice, "bank.deposit", "f_amount", "250", "_n", "a", "_v", "bank");
        assertEquals(250, bal(alice));
        View v = act(alice, "bank.withdraw", "f_amount", "120", "_n", "b", "_v", "bank");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(130, bal(alice));
        assertEquals(120, cash.value(alice.id()));
        cash.online = false;
        View v2 = act(alice, "bank.withdraw", "f_amount", "50", "_n", "c", "_v", "bank");
        assertEquals("err", v2.kind());
        assertEquals(130, bal(alice)); // compense
    }

    @Test
    void transferBetweenPlayers() {
        cash.set(alice.id(), 100);
        act(alice, "bank.deposit", "f_amount", "100", "_n", "a", "_v", "bank");
        View v = act(alice, "bank.transfer", "f_amount", "40", "f_target", "Bob Durand", "f_desc", "loyer", "_n", "t", "_v", "bank");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(60, bal(alice));
        assertEquals(40, bal(bob));
        assertEquals("err", act(alice, "bank.transfer", "f_amount", "10", "f_target", "inconnu", "_v", "bank").kind());
    }

    @Test
    void adminOnlyActionsAndViewsAreForbiddenToPlayers() {
        assertEquals("err", act(alice, "adm.spend", "f_amount", "10", "f_target", "alice", "f_reason", "cadeau", "_v", "treasury").kind());
        assertEquals("err", act(alice, "open", "to", "admin").kind());
        assertEquals("err", act(alice, "open", "to", "treasury").kind());
        assertEquals("err", act(alice, "adm.revenue", "f_amount", "10", "f_reason", "amende", "_v", "main").kind());
        assertEquals(0, bal(alice));
        assertEquals(0, eco.treasury.balance(admin).join());
    }

    @Test
    void royalRevenueAndExpense() {
        cash.set(admin.id(), 300);
        View v = act(admin, "adm.revenue", "f_amount", "200", "f_reason", "amende", "_n", "r1", "_v", "treasury");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(200, eco.treasury.balance(admin).join());
        assertEquals(100, cash.value(admin.id()));
        v = act(admin, "adm.spend", "to", "target", "f_amount", "50", "f_target", "Alice Martin", "f_reason", "récompense", "_n", "s1", "_v", "treasury");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(50, bal(alice));
        assertEquals(150, eco.treasury.balance(admin).join());
        // sans motif : refuse
        assertEquals("err", act(admin, "adm.spend", "to", "target", "f_amount", "5", "f_target", "alice", "f_reason", "", "_v", "treasury").kind());
        // retrait en especes
        v = act(admin, "adm.spend", "to", "cash", "f_amount", "100", "f_reason", "solde de troupes", "_n", "s2", "_v", "treasury");
        assertEquals("ok", v.kind(), v.message());
        assertEquals(50, eco.treasury.balance(admin).join());
        assertEquals(200, cash.value(admin.id()));
    }

    @Test
    void companyCreationFlowThroughUi() {
        View v = act(alice, "req.submit", "f_name", "Forge Royale", "f_desc", "Armes et armures pour le royaume", "f_sector", "Forge", "f_emblem", "forgeron", "_v", "create");
        assertEquals("ok", v.kind(), v.message());
        v = act(admin, "open", "to", "adm_requests");
        assertTrue(text(v).contains("Forge Royale"));
        long rid = eco.companies.pendingRequests(admin).join().get(0).id();
        assertEquals("ok", act(admin, "adm.req.accept", "r", Long.toString(rid), "f_note", "Bienvenue", "_v", "adm_requests").kind());
        List<Company> mine = eco.companies.companiesOf(alice.id()).join();
        assertEquals(1, mine.size());
        long cid = mine.get(0).id();
        String id = Long.toString(cid);
        // recrutement par le proprietaire, puis tentative d'un simple employe de recruter
        eco.players.touch(bob).join();
        assertEquals("ok", act(alice, "emp.hire", "id", id, "f_player", "Bob Durand", "f_salary", "30", "_v", "employees").kind());
        assertEquals("err", act(bob, "emp.hire", "id", id, "f_player", "Alice Martin", "f_salary", "999", "_v", "employees").kind());
        assertEquals("err", act(bob, "emp.salary", "id", id, "p", bob.id().toString(), "f_salary", "9999", "_v", "employees").kind());
        // caisse
        cash.set(alice.id(), 1000);
        act(alice, "bank.deposit", "f_amount", "1000", "_n", "d", "_v", "bank");
        assertEquals("ok", act(alice, "cbank.deposit", "id", id, "f_amount", "400", "_n", "e", "_v", "cbank").kind());
        assertEquals(400, eco.bank.businessBalance(alice, cid).join());
        assertEquals("err", act(bob, "cbank.withdraw", "id", id, "f_amount", "100", "_n", "f", "_v", "cbank").kind());
        assertEquals(400, eco.bank.businessBalance(alice, cid).join());
        // annonce + facture
        assertEquals("ok", act(alice, "ann.publish", "id", id, "vis", "PUBLIC", "f_title", "Ouverture", "f_body", "La forge ouvre ses portes aujourd'hui", "f_cat", "Information", "_v", "cboard").kind());
        assertTrue(text(act(bob, "open", "to", "board")).contains("Ouverture"));
        assertEquals("ok", act(alice, "inv.create", "id", id, "kind", "player", "f_target", "Bob Durand", "f_desc", "Epee", "f_amount", "25", "_v", "cinvoices").kind());
        cash.set(bob.id(), 100);
        act(bob, "bank.deposit", "f_amount", "100", "_n", "g", "_v", "bank");
        long iid = eco.invoices.myInvoices(bob, null, 10).join().get(0).id();
        assertEquals("ok", act(bob, "inv.pay", "i", Long.toString(iid), "_v", "invoices").kind());
        assertEquals(75, bal(bob));
        assertEquals(425, eco.bank.businessBalance(alice, cid).join());
        assertEquals("err", act(bob, "inv.pay", "i", Long.toString(iid), "_v", "invoices").kind()); // pas deux fois
        assertEquals(75, bal(bob));
    }

    @Test
    void everyScreenRendersForPlayerAndAdmin() {
        act(alice, "req.submit", "f_name", "Auberge", "f_desc", "Repas et chambres pour voyageurs", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        long rid = eco.companies.pendingRequests(admin).join().get(0).id();
        act(admin, "adm.req.accept", "r", Long.toString(rid), "f_note", "ok", "_v", "adm_requests");
        String id = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        for (String s : List.of("main", "bank", "create", "companies", "board", "invoices", "tax", "notifs"))
            assertNotEquals("err", act(alice, "open", "to", s).kind(), s);
        for (String s : List.of("company", "employees", "perms", "salaryhist", "cbank", "cboard", "cinvoices", "ctax")) {
            View v = act(alice, "open", "to", s, "id", id, "p", alice.id().toString());
            assertNotEquals("err", v.kind(), s + " : " + v.message());
            // les vues doivent survivre au codec reseau
            assertEquals(v.id(), ViewCodec.fromJson(ViewCodec.toJson(v)).id());
        }
        for (String s : List.of("admin", "treasury", "adm_companies", "adm_requests", "adm_players", "adm_tax", "adm_tx", "adm_taxhist", "adm_ann", "adm_audit", "adm_settings", "adm_limits")) {
            View v = act(admin, "open", "to", s);
            assertNotEquals("err", v.kind(), s + " : " + v.message());
            assertEquals(s, v.id());
        }
        for (String role : List.of("OWNER", "MANAGER", "EMPLOYEE")) assertNotEquals("err", act(admin, "open", "to", "adm_members", "role", role).kind());
        assertEquals("err", act(admin, "open", "to", "nimporte_quoi").kind());
    }

    @Test
    void journalTabForJouCompanies() {
        assertTrue(act(alice, "open", "to", "main").buttons().stream().anyMatch(b -> b.action().equals("ext.journal")), "onglet Journal du royaume");
        act(alice, "req.submit", "f_name", "Gazette Royale", "f_desc", "Le journal du royaume", "f_sector", "Presse", "f_emblem", "JOU", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        String id = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        View co = act(alice, "open", "to", "company", "id", id);
        assertTrue(co.buttons().stream().anyMatch(b -> b.label().equals("Rédaction du journal") && "ext.journal".equals(b.action()) && id.equals(b.args().get("id"))));
        assertEquals("err", ui.errorView(alice, java.util.Map.of("_v", "company", "id", id), "absent").kind());
    }

    @Test
    void bankScreensLivretAndPremiumThroughTheUi() {
        act(alice, "req.submit", "f_name", "Banque Royale", "f_desc", "La banque du royaume", "f_sector", "Banque", "f_emblem", "BAN", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        String bank = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        // le patron voit les deux boutons, regle les taux
        View co = act(alice, "open", "to", "company", "id", bank);
        assertTrue(co.buttons().stream().anyMatch(b -> b.label().equals("Clients de la banque")));
        assertTrue(co.buttons().stream().anyMatch(b -> b.label().equals("Taux et tarifs")));
        assertEquals("ok", act(alice, "bank.rates.save", "id", bank, "f_rate", "0,5", "f_fee", "25", "f_price", "100", "_v", "bank_rates").kind());
        assertEquals(50, eco.savings.rates().join().rateBp());
        assertEquals(2500, eco.savings.rates().join().feeBp());
        assertEquals("err", act(alice, "bank.rates.save", "id", bank, "f_rate", "5", "f_fee", "25", "f_price", "100", "_v", "bank_rates").kind()); // au-dessus du plafond
        assertEquals("err", act(bob, "bank.rates.save", "id", bank, "f_rate", "0,5", "f_fee", "25", "f_price", "100", "_v", "bank_rates").kind());
        // un client de la liste : Livret A puis Premium
        eco.players.touch(bob).join();
        View list = act(alice, "open", "to", "bank_clients", "id", bank);
        assertNotEquals("err", list.kind(), list.message());
        assertTrue(list.lines().stream().anyMatch(l -> l.text().startsWith("Bob")));
        assertEquals("ok", act(alice, "bank.livret.open", "id", bank, "p", bob.id().toString(), "_v", "bank_clients").kind());
        assertEquals("err", act(bob, "bank.livret.open", "id", bank, "p", bob.id().toString(), "_v", "bank_clients").kind());
        eco.bank.deposit(bob, UUID.randomUUID(), 400).join();
        View bobBank = act(bob, "open", "to", "bank");
        assertTrue(bobBank.lines().stream().anyMatch(l -> l.text().startsWith("Livret A")));
        View sd = act(bob, "bank.sav.deposit", "f_amount", "200", "_v", "bank"); assertEquals("ok", sd.kind(), sd.message() + " bal=" + bal(bob));
        assertEquals("ok", act(alice, "bank.premium.open", "id", bank, "p", bob.id().toString(), "_n", "n1", "_v", "bank_clients").kind());
        assertTrue(eco.savings.premium(bob.id()).join());
        assertEquals(List.of(), eco.savings.verify().join());
    }

    @Test
    void adminTaxConfigurationAndExemption() {
        assertEquals("ok", act(admin, "adm.tax.rate", "kind", "BUSINESS_INCOME", "f_rate", "12,5", "_v", "adm_tax").kind());
        TaxRate r = eco.tax.latestRates(admin).join().stream().filter(x -> x.kind() == TaxKind.BUSINESS_INCOME).findFirst().orElseThrow();
        assertEquals(1250, r.rateBp());
        assertEquals("err", act(admin, "adm.tax.rate", "kind", "BUSINESS_INCOME", "f_rate", "150", "_v", "adm_tax").kind());
        assertEquals("err", act(admin, "adm.tax.rate", "kind", "BUSINESS_INCOME", "f_rate", "abc", "_v", "adm_tax").kind());
        assertEquals("ok", act(admin, "adm.tax.exempt", "who", "player", "f_subject", "Alice", "_v", "adm_tax").kind());
        assertEquals("ok", act(admin, "adm.limits", "f_l_title", "50", "f_l_body", "500", "f_l_hour", "3", "f_l_cool", "10", "f_l_active", "20", "_v", "adm_limits").kind());
        assertEquals(3, eco.announcements.limits().join().perHour());
        assertEquals("ok", act(admin, "adm.verify", "_v", "adm_settings").kind());
    }

    @Test
    void adminWhoOwnsACompanyCanIssueInvoicesAndPublish() {
        act(alice, "req.submit", "f_name", "Le tavernier", "f_desc", "Taverne du village", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        String id = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        Actor aliceOp = new Actor(alice.id(), "Alice", true); // meme joueur, devenu operateur
        View v = act(aliceOp, "open", "to", "cinvoices", "id", id);
        assertTrue(v.fields().stream().anyMatch(f -> f.id().equals("f_amount")), "le formulaire de facture doit etre visible");
        assertEquals("ok", act(aliceOp, "inv.create", "id", id, "kind", "player", "f_target", "Bob Durand", "f_desc", "Biere", "f_amount", "12", "_v", "cinvoices").kind());
        assertEquals("ok", act(aliceOp, "ann.publish", "id", id, "vis", "PUBLIC", "f_title", "Ouvert", "f_body", "La taverne est ouverte a tous", "f_cat", "Information", "_v", "cboard").kind());
        // un admin qui n'est PAS membre n'emet toujours rien au nom de l'entreprise
        assertEquals("err", act(admin, "inv.create", "id", id, "kind", "player", "f_target", "Bob Durand", "f_desc", "x", "f_amount", "5", "_v", "cinvoices").kind());
    }

    @Test
    void ownerCanSetOwnSalaryAndIsPaidByPayroll() {
        act(alice, "req.submit", "f_name", "Le tavernier", "f_desc", "Taverne du village", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        long cid = eco.companies.companiesOf(alice.id()).join().get(0).id();
        String id = Long.toString(cid);
        View v = act(alice, "open", "to", "employees", "id", id);
        assertTrue(v.lines().stream().anyMatch(l -> l.btns().stream().anyMatch(b -> b.action().equals("emp.salary"))), "bouton Salaire sur la ligne du patron");
        assertEquals("ok", act(alice, "emp.salary", "id", id, "p", alice.id().toString(), "f_salary", "150", "_v", "employees").kind());
        cash.set(alice.id(), 1000);
        act(alice, "bank.deposit", "f_amount", "1000", "_n", "d", "_v", "bank");
        act(alice, "cbank.deposit", "id", id, "f_amount", "500", "_n", "e", "_v", "cbank");
        eco.payroll.runCompany(cid, 1L).join();
        assertEquals(650, bal(alice));
        assertEquals(350, eco.bank.businessBalance(alice, cid).join());
    }

    @Test
    void invoicesToPlayersUseTheHibouNumberWhenHibouIsInstalled() {
        Map<Integer, UUID> numbers = Map.of(7, bob.id(), 12, alice.id());
        UiService withHibou = new UiService(eco, cash, () -> now, new HibouDirectory() {
            public boolean available() { return true; }
            public Optional<UUID> findByNumber(int n) { return Optional.ofNullable(numbers.get(n)); }
            public int numberOf(UUID p) { return numbers.entrySet().stream().filter(e -> e.getValue().equals(p)).map(Map.Entry::getKey).findFirst().orElse(0); }
        });
        act(alice, "req.submit", "f_name", "Le tavernier", "f_desc", "Taverne du village", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        String id = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        java.util.function.BiFunction<String, String, View> invoice = (target, amount) -> {
            now += 1500;
            return withHibou.handle(alice, "inv.create", m("id", id, "kind", "player", "f_target", target, "f_desc", "Biere", "f_amount", amount, "_v", "cinvoices"));
        };
        assertEquals("err", invoice.apply("Bob", "5").kind());     // le pseudo n'est plus accepte
        assertEquals("err", invoice.apply("99", "5").kind());      // numero inconnu
        assertEquals("ok", invoice.apply("0007", "5").kind());     // numero de hibou
        assertEquals("ok", invoice.apply("n°7", "6").kind());
        assertEquals("ok", invoice.apply("bob durand", "4").kind()); // nom RP (sans tenir compte de la casse)
        List<Invoice> bobs = eco.invoices.myInvoices(bob, null, 10).join();
        assertEquals(3, bobs.size());
        assertEquals("Bob Durand", bobs.get(0).recipientName());
        now += 1500;
        View v = withHibou.handle(alice, "open", m("to", "cinvoices", "id", id));
        assertTrue(v.lines().stream().anyMatch(l -> l.text().contains("hibou n°0007")), "le numero doit s'afficher");
        // sans le mod Hibou, le nom RP suffit
        View plain = act(alice, "inv.create", "id", id, "kind", "player", "f_target", "Bob Durand", "f_desc", "Verre", "f_amount", "3", "_v", "cinvoices");
        assertEquals("ok", plain.kind(), plain.message());
    }

    @Test
    void publicAnnouncementIsBroadcastWithCompanyNameButInternalOneIsNot() {
        List<String> chat = new ArrayList<>();
        UiService svc = new UiService(eco, cash, () -> now, HibouDirectory.NONE, (company, category, title, body) -> chat.add(company + "|" + category + "|" + title + "|" + body));
        act(alice, "req.submit", "f_name", "Le tavernier", "f_desc", "Taverne du village", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        String id = Long.toString(eco.companies.companiesOf(alice.id()).join().get(0).id());
        now += 1500;
        View v = svc.handle(alice, "ann.publish", m("id", id, "vis", "PUBLIC", "f_title", "Soiree musicale", "f_body", "Ce soir, musique et bonne biere", "f_cat", "Evenement", "_v", "cboard"));
        assertEquals("ok", v.kind(), v.message());
        assertEquals(List.of("Le tavernier|Événement|Soiree musicale|Ce soir, musique et bonne biere"), chat);
        now += 1500;
        svc.handle(alice, "ann.publish", m("id", id, "vis", "INTERNAL", "f_title", "Reunion du personnel", "f_body", "Reunion demain matin a la taverne", "f_cat", "Information", "_v", "cboard"));
        assertEquals(1, chat.size()); // l'annonce interne n'est jamais diffusee a tous
        now += 1500;
        svc.handle(alice, "ann.publish", m("id", id, "vis", "PUBLIC", "f_title", "x", "f_body", "trop court", "f_cat", "Information", "_v", "cboard"));
        assertEquals(1, chat.size()); // une publication refusee ne diffuse rien
    }

    @Test
    void rateLimitBlocksBursts() {
        int errors = 0;
        for (int i = 0; i < 12; i++) if (ui.handle(alice, "open", m("to", "main")).kind().equals("err")) errors++;
        assertTrue(errors >= 3, "attendu au moins 3 refus, obtenu " + errors);
        now += 2000;
        assertNotEquals("err", ui.handle(alice, "open", m("to", "main")).kind());
    }

    @Test
    void forgedClientDataCannotEscalate() {
        // un client malveillant envoie des cles internes arbitraires : elles ne changent pas l'identite
        View v = act(alice, "adm.spend", "f_amount", "10", "to", "target", "f_target", "alice", "f_reason", "x", "admin", "true", "actor", admin.id().toString(), "_v", "treasury");
        assertEquals("err", v.kind());
        assertEquals("err", act(alice, "action.inconnue", "_v", "main").kind());
        assertEquals("err", act(alice, "emp.fire", "id", "9999", "p", alice.id().toString(), "_v", "main").kind());
    }

    private static String text(View v) {
        StringBuilder b = new StringBuilder(v.title());
        for (View.Line l : v.lines()) b.append('\n').append(l.text());
        return b.toString();
    }

    @Test
    void companiesAreFoundAndPaidByMatricule() {
        act(alice, "req.submit", "f_name", "Forge Royale", "f_desc", "Armes et armures", "f_sector", "Forge", "f_emblem", "", "_v", "create");
        act(bob, "req.submit", "f_name", "Taverne du Lion", "f_desc", "Biere et repas", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        for (CompanyRequest r : eco.companies.pendingRequests(admin).join())
            act(admin, "adm.req.accept", "r", Long.toString(r.id()), "f_note", "ok", "_v", "adm_requests");
        Company forge = eco.companies.companiesOf(alice.id()).join().get(0);
        Company taverne = eco.companies.companiesOf(bob.id()).join().get(0);
        assertNotNull(forge.matricule());
        assertNotEquals(forge.matricule(), taverne.matricule());
        assertTrue(forge.matricule().matches("E-\\d{4}"));
        assertTrue(text(act(alice, "open", "to", "company", "id", Long.toString(forge.id()))).contains(forge.matricule()));
        // recherche : matricule complet, minuscules, chiffres seuls
        assertEquals(taverne.id(), eco.companies.findActiveByName(taverne.matricule()).join().orElseThrow().id());
        assertEquals(taverne.id(), eco.companies.findActiveByName(taverne.matricule().toLowerCase()).join().orElseThrow().id());
        assertEquals(taverne.id(), eco.companies.findActiveByName(Long.toString(taverne.id())).join().orElseThrow().id());
        assertTrue(eco.companies.findActiveByName("E-9999").join().isEmpty());
        // facture d'entreprise a entreprise, designee par matricule
        assertEquals("ok", act(alice, "inv.create", "id", Long.toString(forge.id()), "kind", "company", "f_target", taverne.matricule(),
                "f_desc", "Fer", "f_amount", "20", "_v", "cinvoices").kind());
        assertEquals(1, eco.invoices.receivedByCompany(bob, taverne.id(), null, 10).join().size());
    }

    @Test
    void royalStaffScreensEmblemsAndCensusAccess() {
        act(alice, "req.submit", "f_name", "Forge Royale", "f_desc", "Armes et armures", "f_sector", "Forge", "f_emblem", "", "_v", "create");
        long rid = eco.companies.pendingRequests(admin).join().get(0).id();
        act(admin, "adm.req.accept", "r", Long.toString(rid), "f_note", "ok", "_v", "adm_requests");
        Company forge = eco.companies.companiesOf(alice.id()).join().get(0);
        // le recensement est ferme a un simple joueur, meme par l'ecran
        assertEquals("err", act(bob, "open", "to", "adm_census").kind());
        assertEquals("err", act(bob, "adm.census.save", "p", bob.id().toString(), "f_first", "Bob", "f_last", "Durand", "f_age", "20", "_v", "adm_census_p").kind());
        // l'admin recrute Bob comme employe de la couronne
        View staff = act(admin, "open", "to", "adm_staff");
        assertNotEquals("err", staff.kind());
        assertEquals("ok", act(admin, "adm.staff.hire", "f_player", "Bob Durand", "f_title", "Greffier", "f_salary", "40", "_v", "adm_staff").kind());
        assertTrue(text(act(admin, "open", "to", "adm_staff")).contains("Bob"));
        // Bob (non admin) recense Alice
        assertTrue(eco.census.canCensus(bob).join());
        assertNotEquals("err", act(bob, "open", "to", "adm_census").kind());
        assertEquals("ok", act(bob, "adm.census.save", "p", alice.id().toString(), "f_first", "Alice", "f_last", "Martin", "f_age", "25", "f_prof", "", "_v", "adm_census_p").kind());
        assertEquals("ok", act(bob, "adm.census.validate", "p", alice.id().toString(), "_v", "adm_census_p").kind());
        assertTrue(eco.census.get(alice.id()).join().orElseThrow().validated());
        // mais Bob n'est pas admin : pas d'ecran admin ni de gestion du personnel
        assertEquals("err", act(bob, "open", "to", "adm_staff").kind());
        assertEquals("err", act(bob, "adm.staff.fire", "p", bob.id().toString(), "_v", "adm_staff").kind());
        // emblemes : refus d'une valeur inconnue, changement par l'admin, jamais par le patron
        assertEquals("err", act(admin, "adm.co.emblem", "id", Long.toString(forge.id()), "f_emblem", "dragon", "_v", "adm_companies").kind());
        assertEquals("ok", act(admin, "adm.co.emblem", "id", Long.toString(forge.id()), "f_emblem", "forgeron", "_v", "adm_companies").kind());
        assertEquals("FOR", eco.companies.get(admin, forge.id()).join().emblem());
        assertEquals("err", act(alice, "adm.co.emblem", "id", Long.toString(forge.id()), "f_emblem", "aucun", "_v", "adm_companies").kind());
        assertEquals("FOR", eco.companies.get(admin, forge.id()).join().emblem());
        // fiche du joueur en lecture seule : plus de saisie par le joueur
        View mine = act(alice, "open", "to", "census");
        assertTrue(mine.fields().isEmpty());
        assertEquals("err", act(alice, "census.save", "f_first", "X", "f_last", "Y", "f_age", "20", "_v", "census").kind());
    }

    @Test
    void cashRegisterStockAndAccountingThroughTheScreens() {
        act(alice, "req.submit", "f_name", "Boulangerie", "f_desc", "Pain et gateaux", "f_sector", "Taverne", "f_emblem", "", "_v", "create");
        long rid = eco.companies.pendingRequests(admin).join().get(0).id();
        act(admin, "adm.req.accept", "r", Long.toString(rid), "f_note", "ok", "_v", "adm_requests");
        Company shop = eco.companies.companiesOf(alice.id()).join().get(0);
        String id = Long.toString(shop.id());
        // la fiche entreprise propose caisse, stock et comptabilite au patron
        View company = act(alice, "open", "to", "company", "id", id);
        assertTrue(company.buttons().stream().anyMatch(b -> b.label().equals("Caisse")));
        assertTrue(company.buttons().stream().anyMatch(b -> b.label().equals("Comptabilité")));
        // un employe sans droit n'a ni caisse ni stock
        assertEquals("ok", act(alice, "emp.hire", "f_player", "Bob Durand", "f_salary", "0", "_v", "employees", "id", id).kind());
        assertEquals("err", act(bob, "open", "to", "pos", "id", id).kind());
        // creation d'un produit par ecran
        assertEquals("ok", act(alice, "stock.create", "f_sku", "PAIN", "f_name", "Pain", "f_price", "5", "f_cost", "2", "f_qty", "10", "f_min", "3", "_v", "stock", "id", id).kind());
        assertEquals("err", act(alice, "stock.create", "f_sku", "PAIN", "f_name", "Doublon", "f_price", "5", "f_cost", "2", "f_qty", "1", "f_min", "0", "_v", "stock", "id", id).kind());
        // recettes : farine + eau -> pain, par les ecrans
        assertEquals("ok", act(alice, "stock.create", "f_sku", "FAR", "f_name", "Zfarine", "f_price", "3", "f_cost", "1", "f_qty", "20", "f_min", "0", "_v", "stock", "id", id).kind());
        assertEquals("ok", act(alice, "stock.create", "f_sku", "ZPAIN", "f_name", "Zpain", "f_price", "9", "f_cost", "0", "f_qty", "0", "f_min", "0", "_v", "stock", "id", id).kind());
        assertEquals("ok", act(alice, "recipe.create", "f_name", "Pain maison", "f_sku", "ZPAIN", "f_qty", "2", "_v", "recipes", "id", id).kind());
        long rc = eco.recipes.list(alice, shop.id()).join().get(0).id();
        assertEquals("ok", act(alice, "recipe.ing.set", "f_sku", "FAR", "f_iqty", "4", "_v", "recipe", "id", id, "rc", Long.toString(rc)).kind());
        View rv = act(alice, "open", "to", "recipe", "id", id, "rc", Long.toString(rc));
        assertTrue(rv.buttons().stream().anyMatch(b -> b.label().equals("Fabriquer")));
        assertEquals("ok", act(alice, "recipe.craft", "f_times", "3", "_v", "recipe", "id", id, "rc", Long.toString(rc)).kind());
        assertEquals(8, eco.stock.list(alice, shop.id(), false).join().stream().filter(p -> p.sku().equals("FAR")).findFirst().orElseThrow().stock());
        assertEquals("err", act(alice, "recipe.craft", "f_times", "9", "_v", "recipe", "id", id, "rc", Long.toString(rc)).kind());
        assertEquals("err", act(bob, "open", "to", "recipes", "id", id).kind());
        assertEquals("ok", act(alice, "recipe.delete", "_v", "recipe", "id", id, "rc", Long.toString(rc)).kind());
        long pain = eco.stock.list(alice, shop.id(), false).join().get(0).id();
        String pr = Long.toString(pain);
        // panier : on ne peut pas depasser le stock
        assertNotEquals("err", act(alice, "pos.add", "pr", pr, "q", "4", "_v", "pos", "id", id).kind());
        assertEquals("err", act(alice, "pos.add", "pr", pr, "q", "7", "_v", "pos", "id", id).kind());
        assertTrue(text(act(alice, "open", "to", "pos", "id", id)).contains("4 × Pain = 20 écus"));
        assertNotEquals("err", act(alice, "pos.sub", "pr", pr, "_v", "pos", "id", id).kind());
        // vente au comptoir
        View sold = act(alice, "pos.checkout", "f_customer", "", "_v", "pos", "id", id);
        assertEquals("ok", sold.kind(), sold.message());
        assertTrue(sold.message().contains("encaissée : 15 écus"), sold.message());
        assertEquals(7, eco.stock.get(alice, pain).join().stock());
        assertEquals("err", act(alice, "pos.checkout", "f_customer", "", "_v", "pos", "id", id).kind()); // panier vide
        // vente facturee a Bob par pseudo, puis paiement
        cash.set(bob.id(), 100);
        act(bob, "bank.deposit", "f_amount", "50", "_n", "n9", "_v", "bank");
        act(alice, "pos.add", "pr", pr, "q", "2", "_v", "pos", "id", id);
        View billed = act(alice, "pos.checkout", "f_customer", "Bob Durand", "_v", "pos", "id", id);
        assertEquals("ok", billed.kind(), billed.message());
        assertEquals(5, eco.stock.get(alice, pain).join().stock());
        long inv = eco.invoices.issuedByCompany(alice, shop.id(), null, 5).join().get(0).id();
        assertEquals("ok", act(bob, "inv.pay", "i", Long.toString(inv), "_v", "invoices").kind());
        // ecrans de lecture
        String sales = text(act(alice, "open", "to", "sales", "id", id));
        assertTrue(sales.contains("V-000001") && sales.contains("V-000002") && sales.contains("Payée"), sales);
        String acct = text(act(alice, "open", "to", "acct", "id", id, "per", "all"));
        assertTrue(acct.contains("Ventes (2) : 25 écus"), acct);
        assertTrue(acct.contains("Résultat : 15 écus"), acct); // 25 de ventes - 5 pains x 2 écus de cout
        assertNotEquals("err", act(alice, "open", "to", "acct_journal", "id", id, "per", "all").kind());
        assertEquals("ok", act(alice, "acct.manual", "kind", "expense", "f_cat", "Loyer", "f_label", "Loyer de la semaine", "f_amount", "5", "_v", "acct_manual", "id", id).kind());
        // le patron remet la vente au comptoir en stock, Bob (sans droit) ne le peut pas
        long cashSale = eco.sales.list(alice, shop.id(), null, 5, 0).join().stream().filter(x -> x.payment().equals("CASH")).findFirst().orElseThrow().id();
        assertEquals("err", act(bob, "sale.cancel", "s", Long.toString(cashSale), "_v", "sales", "id", id).kind());
        assertEquals("ok", act(alice, "sale.cancel", "s", Long.toString(cashSale), "_v", "sales", "id", id).kind());
        assertEquals(8, eco.stock.get(alice, pain).join().stock());
    }

    @Test
    void oreBuybackAndMarginThroughTheScreens() {
        act(alice, "req.submit", "f_name", "Forge du Nord", "f_desc", "Armes et armures", "f_sector", "Forge", "f_emblem", "", "_v", "create");
        long rid = eco.companies.pendingRequests(admin).join().get(0).id();
        act(admin, "adm.req.accept", "r", Long.toString(rid), "f_note", "ok", "_v", "adm_requests");
        Company forge = eco.companies.companiesOf(alice.id()).join().get(0);
        String id = Long.toString(forge.id());
        eco.bank.deposit(alice, UUID.randomUUID(), 1000).join();
        eco.bank.businessDeposit(alice, forge.id(), UUID.randomUUID(), 600).join();
        // article cree avec une marge de 50 % et un tarif de rachat de 4 écus
        assertEquals("ok", act(alice, "stock.create", "f_sku", "FER", "f_name", "Minerai de fer", "f_price", "", "f_cost", "4", "f_margin", "50", "f_buy", "4", "f_qty", "0", "f_min", "0", "_v", "stock", "id", id).kind());
        StockManager.Product fer = eco.stock.list(alice, forge.id(), false).join().get(0);
        assertEquals(6, fer.price());
        assertEquals("err", act(alice, "stock.create", "f_name", "Mauvaise marge", "f_price", "1", "f_cost", "1", "f_margin", "abc", "_v", "stock", "id", id).kind());
        // ecran de rachat : choisir l'article, payer Bob
        String pr = Long.toString(fer.id());
        assertTrue(text(act(alice, "open", "to", "buyback", "id", id, "pr", pr)).contains("rachat 4 écus l'unité"));
        View paid = act(alice, "buyback.pay", "f_seller", "Bob Durand", "f_qty", "25", "pr", pr, "_v", "buyback", "id", id);
        assertEquals("ok", paid.kind(), paid.message());
        assertTrue(paid.message().contains("R-000001") && paid.message().contains("100 écus"), paid.message());
        assertEquals(100, eco.bank.personalBalance(bob).join());
        assertEquals(25, eco.stock.get(alice, fer.id()).join().stock());
        assertTrue(text(act(alice, "open", "to", "buyback", "id", id)).contains("R-000001"));
        // le tarif se change a l'ecran, un employe sans droit ne peut rien
        assertEquals("ok", act(alice, "buyback.price", "f_buy", "5", "pr", pr, "_v", "buyback", "id", id).kind());
        assertEquals(5, eco.stock.get(alice, fer.id()).join().buyback());
        assertEquals("err", act(bob, "buyback.pay", "f_seller", "Bob Durand", "f_qty", "1", "pr", pr, "_v", "buyback", "id", id).kind());
        assertTrue(text(act(alice, "open", "to", "acct", "id", id, "per", "all")).contains("rachats de marchandise aux joueurs : 100 écus"));
    }
    @Test
    void playersAreDesignatedAndShownByRpNameNeverByPseudo() {
        cash.set(alice.id(), 100);
        act(alice, "bank.deposit", "f_amount", "100", "_n", "d1", "_v", "bank");
        assertEquals("err", act(alice, "bank.transfer", "f_amount", "10", "f_target", "Bob", "f_desc", "x", "_n", "t0", "_v", "bank").kind(), "le pseudo est refusé à un joueur");
        assertEquals("ok", act(alice, "bank.transfer", "f_amount", "10", "f_target", "bob durand", "f_desc", "x", "_n", "t1", "_v", "bank").kind());
        String msg = eco.notifications.history(bob.id(), 5, 0).join().get(0).message();
        assertTrue(msg.endsWith("de Alice Martin."), msg + " : le message doit citer le nom RP");
        assertEquals("Bienvenue, Alice Martin", act(alice, "open", "to", "main").lines().get(0).text());
        // l'administration garde le pseudo pour la modération
        cash.set(admin.id(), 50);
        assertEquals("ok", act(admin, "adm.revenue", "f_amount", "50", "f_reason", "amende", "_n", "r9", "_v", "treasury").kind());
        assertEquals("ok", act(admin, "adm.spend", "to", "target", "f_amount", "5", "f_target", "Alice", "f_reason", "modération", "_n", "s9", "_v", "treasury").kind());
        // sans fiche de recensement : « Citoyen sans fiche », jamais le pseudo
        Actor carl = new Actor(UUID.randomUUID(), "CarlPseudo", false);
        eco.players.touch(carl).join();
        assertEquals("Citoyen sans fiche", eco.players.displayName(carl.id()).join());
        assertEquals("err", act(alice, "bank.transfer", "f_amount", "5", "f_target", "CarlPseudo", "f_desc", "x", "_n", "t2", "_v", "bank").kind());
        // deux citoyens, meme nom RP : ambigu
        eco.census.adminSet(admin, carl.id(), "Bob", "Durand", "40", "").join();
        View amb = act(alice, "bank.transfer", "f_amount", "5", "f_target", "Bob Durand", "f_desc", "x", "_n", "t3", "_v", "bank");
        assertEquals("err", amb.kind());
        assertTrue(amb.message().contains("Plusieurs citoyens"), amb.message());
    }
    @Test
    void serviceRequestsThroughTheScreensFromRequestToPayment() {
        ItemCatalog catalog = new ItemCatalog() {
            final List<Entry> all = List.of(new Entry("minecraft:iron_ore", "Iron Ore"), new Entry("minecraft:oak_log", "Oak Log"));
            public List<Entry> search(String q, int limit, int offset) {
                String w = q == null ? "" : q.trim().toLowerCase();
                return all.stream().filter(e -> e.id().contains(w)).skip(offset).limit(limit).toList();
            }
            public Optional<Entry> get(String id) { return all.stream().filter(e -> e.id().equals(id)).findFirst(); }
            public boolean available() { return true; }
        };
        UiService svc = new UiService(eco, cash, () -> now, HibouDirectory.NONE, Broadcaster.NONE, catalog);
        java.util.function.BiFunction<Actor, String[], View> h = (who, kv) -> { now += 1500; return svc.handle(who, kv[0], m(java.util.Arrays.copyOfRange(kv, 1, kv.length))); };
        act(alice, "req.submit", "f_name", "Forge Royale", "f_desc", "Armes et armures", "f_sector", "Forge", "f_emblem", "", "_v", "create");
        act(admin, "adm.req.accept", "r", Long.toString(eco.companies.pendingRequests(admin).join().get(0).id()), "f_note", "ok", "_v", "adm_requests");
        long cid = eco.companies.companiesOf(alice.id()).join().get(0).id();
        String id = Long.toString(cid);
        eco.transactions.execute(new TxRequest(UUID.randomUUID(), TxType.ADJUSTMENT, 500, AccountRef.cash(), AccountRef.business(cid), "fonds", alice.id())).join();

        // la fiche entreprise propose « Services » ; la recherche de bloc puis le choix
        assertTrue(act(alice, "open", "to", "company", "id", id).buttons().stream().anyMatch(b -> b.label().equals("Services")));
        View v = h.apply(alice, new String[]{"svc.search", "id", id, "_v", "svc_new", "f_q", "iron"});
        assertTrue(v.lines().stream().anyMatch(l -> l.text().contains("Iron Ore") && l.btns().stream().anyMatch(b -> b.label().equals("Choisir"))), text(v));
        v = h.apply(alice, new String[]{"svc.pick", "id", id, "_v", "svc_new", "blk", "minecraft:iron_ore"});
        assertTrue(v.fields().stream().anyMatch(f -> f.id().equals("f_reward")) && text(v).contains("Iron Ore"), text(v));
        // bloc inconnu et recompense trop haute : refus
        assertEquals("err", h.apply(alice, new String[]{"svc.create", "id", id, "_v", "svc_new", "blk", "minecraft:nope", "f_qty", "5", "f_reward", "10"}).kind());
        assertEquals("err", h.apply(alice, new String[]{"svc.create", "id", id, "_v", "svc_new", "blk", "minecraft:iron_ore", "f_qty", "5", "f_reward", "9999"}).kind());
        assertEquals("err", h.apply(bob, new String[]{"svc.create", "id", id, "_v", "svc_new", "blk", "minecraft:iron_ore", "f_qty", "5", "f_reward", "10"}).kind());
        v = h.apply(alice, new String[]{"svc.create", "id", id, "_v", "svc_new", "blk", "minecraft:iron_ore", "f_qty", "32", "f_reward", "200", "f_note", "vite"});
        assertEquals("ok", v.kind(), v.message());
        assertEquals("svc_company", v.id());
        assertTrue(text(v).contains("32 × Iron Ore") && text(v).contains("Ouverte"), text(v));

        // Bob (Bob Durand) voit la demande sur le tableau et l'accepte
        v = h.apply(bob, new String[]{"open", "to", "svc_board"});
        assertTrue(text(v).contains("Forge Royale") && text(v).contains("32 × Iron Ore"), text(v));
        long sv = eco.services.listOpen(bob, "", 5, 0).join().get(0).id();
        v = h.apply(bob, new String[]{"svc.accept", "sv", Long.toString(sv), "_v", "svc_board"});
        assertEquals("ok", v.kind(), v.message());
        assertTrue(text(v).contains("Vos services en cours"), text(v));
        // le patron voit qui a pris la demande (nom RP) et valide : virement vers Bob
        v = h.apply(alice, new String[]{"open", "to", "svc_company", "id", id});
        assertTrue(text(v).contains("pris par Bob Durand") && !text(v).contains("pris par Bob\n"), text(v));
        assertEquals("err", h.apply(bob, new String[]{"svc.validate", "sv", Long.toString(sv), "id", id, "_v", "svc_company"}).kind());
        v = h.apply(alice, new String[]{"svc.validate", "sv", Long.toString(sv), "id", id, "_v", "svc_company"});
        assertEquals("ok", v.kind(), v.message());
        assertEquals(200, bal(bob));
        assertEquals(300, eco.bank.businessBalance(alice, cid).join());
        assertTrue(text(h.apply(bob, new String[]{"open", "to", "svc_board"})).contains("Derniers services payés"));
        // le panneau web gere les demandes mais pas le tableau des joueurs
        assertTrue(fr.citizen.economy.web.WebPolicy.viewAllowed("svc_company", false) && fr.citizen.economy.web.WebPolicy.viewAllowed("svc_new", false));
        assertFalse(fr.citizen.economy.web.WebPolicy.viewAllowed("svc_board", false));
        assertTrue(fr.citizen.economy.web.WebPolicy.actionAllowed("svc.validate", false) && !fr.citizen.economy.web.WebPolicy.actionAllowed("svc.accept", false));
        // sans catalogue (mod absent), on ne peut pas composer une demande mais l'ecran reste propre
        View none = act(alice, "open", "to", "svc_new", "id", id);
        assertEquals("info", none.kind());
        assertTrue(text(none).contains("pas disponible"), text(none));
    }
}
