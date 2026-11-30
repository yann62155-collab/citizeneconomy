package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class SavingsTest {
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor boss = new Actor(UUID.randomUUID(), "Banquier", false);
    final Actor teller = new Actor(UUID.randomUUID(), "Guichetier", false);
    final Actor alice = new Actor(UUID.randomUUID(), "Alice", false);
    final Actor bob = new Actor(UUID.randomUUID(), "Bob", false);
    long bank;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, boss, teller, alice, bob)) eco.players.touch(a).join();
        eco.companies.submitRequest(boss, "Banque Royale", "La banque", "Banque", "BAN").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        bank = eco.companies.companiesOf(boss.id()).join().get(0).id();
        eco.employees.hire(boss, bank, teller.id(), teller.name(), 0).join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); } catch (EconomyException e) { return e.code(); }
        throw new AssertionError("aucune erreur levée");
    }

    void cash(Actor a, long amount) { eco.bank.deposit(a, UUID.randomUUID(), amount).join(); }

    void makePremium(Actor a) {
        eco.savings.openPremium(boss, a.id(), UUID.randomUUID()).join();
    }

    void fundTreasury(long amount) {
        eco.transactions.execute(new TxRequest(UUID.randomUUID(), TxType.ROYAL_REVENUE, amount, AccountRef.cash(), AccountRef.treasury(), "dotation", null)).join();
    }

    void noBalanceProblem() {
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
        assertEquals(List.of(), eco.savings.verify().join());
    }

    @Test
    void basicAccountIsCappedAt2000AndPremiumLiftsIt() {
        cash(alice, 1500);
        assertEquals("BASIC_LIMIT", code(() -> cash(alice, 501)));
        cash(alice, 500);
        assertEquals(2000, eco.bank.personalBalance(alice).join());
        assertEquals("BASIC_LIMIT", code(() -> { cash(bob, 100); eco.bank.transfer(bob, UUID.randomUUID(), alice.id(), 1, "x").join(); }));
        eco.savings.setRates(boss, 10, 2000, 0).join();
        makePremium(alice);
        cash(alice, 5000);
        assertEquals(7000, eco.bank.personalBalance(alice).join());
        noBalanceProblem();
    }

    @Test
    void premiumPriceIsPaidToTheBankAndOnlyStaffCanOpenAccounts() {
        cash(alice, 1000);
        assertEquals("FORBIDDEN", code(() -> eco.savings.openLivret(bob, alice.id()).join()));
        assertEquals("FORBIDDEN", code(() -> eco.savings.openLivret(teller, alice.id()).join())); // employe sans le droit
        eco.employees.setPermissions(boss, bank, teller.id(), Permission.OPEN_ACCOUNTS.bit()).join();
        eco.savings.setRates(boss, 10, 2000, 300).join();
        UUID tx = UUID.randomUUID();
        assertTrue(eco.savings.openPremium(teller, alice.id(), tx).join());
        assertEquals(700, eco.bank.personalBalance(alice).join());
        assertEquals(300, eco.bank.businessBalance(boss, bank).join());
        assertEquals("ALREADY", code(() -> eco.savings.openPremium(teller, alice.id(), UUID.randomUUID()).join()));
        // pas assez d'argent pour le Premium : rien n'est ouvert
        assertEquals("INSUFFICIENT_FUNDS", code(() -> eco.savings.openPremium(teller, bob.id(), UUID.randomUUID()).join()));
        assertFalse(eco.savings.premium(bob.id()).join());
        noBalanceProblem();
    }

    @Test
    void onlyTheBossSetsTheRatesWithinTheCap() {
        assertEquals("FORBIDDEN", code(() -> eco.savings.setRates(teller, 10, 2000, 100).join()));
        assertEquals("FORBIDDEN", code(() -> eco.savings.setRates(alice, 10, 2000, 100).join()));
        assertEquals("BAD_RATE", code(() -> eco.savings.setRates(boss, 101, 2000, 100).join()));
        assertEquals("BAD_RATE", code(() -> eco.savings.setRates(boss, 10, 10001, 100).join()));
        assertEquals("BAD_AMOUNT", code(() -> eco.savings.setRates(boss, 10, 2000, -1).join()));
        SavingsManager.Rates r = eco.savings.setRates(boss, 50, 1000, 400).join();
        assertEquals(50, r.rateBp()); assertEquals(1000, r.feeBp()); assertEquals(400, r.premiumPrice());
        // un admin releve le plafond puis le patron peut depasser 1 %
        eco.savings.setMaxRate(admin, 300).join();
        assertEquals(300, eco.savings.setRates(boss, 300, 0, 0).join().rateBp());
        assertEquals("FORBIDDEN", code(() -> eco.savings.setMaxRate(boss, 500).join()));
    }

    @Test
    void livretFlowsAndCap() {
        eco.savings.setRates(boss, 10, 2000, 0).join();
        makePremium(alice);
        cash(alice, 25_000);
        assertEquals("NO_LIVRET", code(() -> eco.savings.deposit(alice, UUID.randomUUID(), 100).join()));
        eco.savings.openLivret(boss, alice.id()).join();
        assertEquals("ALREADY", code(() -> eco.savings.openLivret(boss, alice.id()).join()));
        UUID tx = UUID.randomUUID();
        assertEquals(5000, eco.savings.deposit(alice, tx, 5000).join());
        assertEquals(5000, eco.savings.deposit(alice, tx, 5000).join());   // rejeu : une seule fois
        assertEquals(20_000, eco.bank.personalBalance(alice).join());
        assertEquals("SAVINGS_FULL", code(() -> eco.savings.deposit(alice, UUID.randomUUID(), 15_001).join()));
        assertEquals(20_000, eco.savings.deposit(alice, UUID.randomUUID(), 15_000).join());
        assertEquals("SAVINGS_FULL", code(() -> eco.savings.deposit(alice, UUID.randomUUID(), 1).join()));
        assertEquals("INSUFFICIENT_FUNDS", code(() -> eco.savings.withdraw(alice, UUID.randomUUID(), 20_001).join()));
        assertEquals(19_000, eco.savings.withdraw(alice, UUID.randomUUID(), 1000).join());
        assertEquals(6000, eco.bank.personalBalance(alice).join());
        assertEquals("NO_LIVRET", code(() -> eco.savings.withdraw(bob, UUID.randomUUID(), 1).join()));
        noBalanceProblem();
    }

    @Test
    void withdrawingToAFullBasicAccountIsRefusedAndNothingMoves() {
        eco.savings.setRates(boss, 10, 2000, 0).join();
        makePremium(alice);
        cash(alice, 5000);
        eco.savings.openLivret(boss, alice.id()).join();
        eco.savings.deposit(alice, UUID.randomUUID(), 4000).join();
        db.write(c -> Sql.update(c, "DELETE FROM premium_accounts WHERE player_uuid = ?", alice.id().toString())).join();
        assertEquals(1000, eco.bank.personalBalance(alice).join());
        assertEquals("BASIC_LIMIT", code(() -> eco.savings.withdraw(alice, UUID.randomUUID(), 1500).join()));
        assertEquals(4000, eco.savings.livret(alice.id()).join().orElseThrow().balance());
        assertEquals(1000, eco.bank.personalBalance(alice).join());
        assertEquals(3000, eco.savings.withdraw(alice, UUID.randomUUID(), 1000).join());
        noBalanceProblem();
    }

    private long day = 1_700_000_000_000L;

    @Test
    void dailyInterestIsPaidByTheTreasuryAndTheBankKeepsTheFee() {
        eco.savings.setRates(boss, 100, 2000, 0).join();            // 1 % par jour, 20 % de prelevement
        makePremium(alice);
        cash(alice, 10_000);
        eco.savings.openLivret(boss, alice.id()).join();
        eco.savings.deposit(alice, UUID.randomUUID(), 10_000).join();
        fundTreasury(10_000);
        assertEquals(0, eco.savings.accrue(day).join());               // premier passage : aligne seulement le jour
        assertEquals(1, eco.savings.accrue(day + 86_400_000L).join());
        assertEquals(1, eco.savings.accrue(day + 2 * 86_400_000L).join());
        // jour 1 : brut 100, prelevement 20, net 80 ; jour 2 : solde 10 080 -> brut 100, prelevement 20, net 80
        assertEquals(10_160, eco.savings.livret(alice.id()).join().orElseThrow().balance());
        assertEquals(40, eco.bank.businessBalance(boss, bank).join());
        assertEquals(10_000 - 160 - 40, eco.treasury.balance(admin).join());
        assertEquals(0, eco.savings.accrue(day + 2 * 86_400_000L + 1000).join()); // meme jour : rien
        noBalanceProblem();
    }

    @Test
    void emptyTreasurySkipsInterestWithoutBreakingAnything() {
        eco.savings.setRates(boss, 100, 2000, 0).join();
        makePremium(alice);
        cash(alice, 1000);
        eco.savings.openLivret(boss, alice.id()).join();
        eco.savings.deposit(alice, UUID.randomUUID(), 1000).join();
        eco.savings.accrue(day).join();
        assertEquals(0, eco.savings.accrue(day + 86_400_000L).join());
        assertEquals(1000, eco.savings.livret(alice.id()).join().orElseThrow().balance());
        noBalanceProblem();
    }

    @Test
    void salaryToAFullBasicAccountStaysUnpaidAndIsNotified() {
        eco.employees.hire(boss, bank, bob.id(), bob.name(), 500).join();
        cash(boss, 1000); // le patron alimente la caisse de la banque
        eco.bank.businessDeposit(boss, bank, UUID.randomUUID(), 1000).join();
        cash(bob, 2000);
        long before = eco.bank.businessBalance(boss, bank).join();
        eco.payroll.runAll(7L).join();
        assertEquals(2000, eco.bank.personalBalance(bob).join());
        assertEquals(before, eco.bank.businessBalance(boss, bank).join());
        assertTrue(eco.notifications.history(bob.id(), 20, 0).join().stream().anyMatch(n -> n.message().contains("compte basique")));
        noBalanceProblem();
    }
}
