package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class LoanTest {
    static final long DAY = 86_400_000L;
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
        eco.bank.deposit(boss, UUID.randomUUID(), 2000).join();
        eco.bank.businessDeposit(boss, bank, UUID.randomUUID(), 2000).join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); } catch (EconomyException e) { return e.code(); }
        throw new AssertionError("aucune erreur levée");
    }

    long bal(Actor a) { return eco.bank.personalBalance(a).join(); }
    long bankBal() { return eco.bank.businessBalance(boss, bank).join(); }

    LoanManager.Loan loanOf(Actor a) { return eco.loans.mine(a.id()).join().get(0); }

    void noBalanceProblem() {
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
        assertEquals(List.of(), eco.savings.verify().join());
    }

    @Test
    void offerAcceptDailyPaymentsMissedDayAndEarlyRepayment() {
        long now = System.currentTimeMillis();
        assertEquals("FORBIDDEN", code(() -> eco.loans.offer(teller, bob.id(), 1000, 10, 1000).join())); // simple employe
        assertEquals("FORBIDDEN", code(() -> eco.loans.offer(boss, teller.id(), 100, 10, 1000).join())); // membre de la banque
        assertEquals("INSUFFICIENT_FUNDS", code(() -> eco.loans.offer(boss, bob.id(), 5000, 10, 1000).join()));

        assertEquals("FORBIDDEN", code(() -> eco.loans.risk(alice, bob.id(), 1000, 10).join())); // pas de la banque
        LoanManager.Risk r = eco.loans.risk(boss, bob.id(), 1000, 10).join();
        assertTrue(r.score() >= 0 && r.score() <= 100);

        long id = eco.loans.offer(boss, bob.id(), 1000, 10, 1000).join(); // 10 % : 1100 a rendre, 110 par jour
        assertEquals("ALREADY", code(() -> eco.loans.offer(boss, bob.id(), 100, 5, 0).join()));
        assertEquals("FORBIDDEN", code(() -> eco.loans.accept(alice, id).join()));
        LoanManager.Loan l = eco.loans.accept(bob, id).join();
        assertEquals("ACTIVE", l.status());
        assertEquals(1100, l.totalDue());
        assertEquals(110, l.dailyAmount());
        assertEquals(1000, bal(bob));
        assertEquals(1000, bankBal());

        eco.loans.collect(now).join();            // premier passage : point de depart, rien preleve
        assertEquals(1000, bal(bob));
        eco.loans.collect(now + DAY).join();      // jour 1
        assertEquals(890, bal(bob));
        assertEquals(1110, bankBal());
        eco.loans.collect(now + DAY).join();      // meme jour : rien de plus
        assertEquals(890, bal(bob));

        eco.bank.withdraw(bob, UUID.randomUUID(), 850).join(); // il ne reste que 40
        eco.loans.collect(now + 2 * DAY).join();
        assertEquals(0, bal(bob));
        l = loanOf(bob);
        assertEquals(1, l.missedDays());
        assertEquals(150, l.repaid());

        eco.bank.deposit(bob, UUID.randomUUID(), 2000).join();
        assertEquals(950, eco.loans.repayNow(bob, id, UUID.randomUUID()).join());
        assertTrue(eco.loans.mine(bob.id()).join().isEmpty()); // rembourse
        assertEquals(1050, bal(bob));
        assertEquals(2100, bankBal());
        noBalanceProblem();
    }

    @Test
    void unlistedBorrowerIsRecoveredFromAccountThenLivretAfterConfirmation() {
        eco.savings.openLivret(boss, alice.id()).join();
        eco.bank.deposit(alice, UUID.randomUUID(), 300).join();
        eco.savings.deposit(alice, UUID.randomUUID(), 300).join();
        long id = eco.loans.offer(boss, alice.id(), 1500, 15, 0).join();
        eco.loans.accept(alice, id).join();
        eco.bank.withdraw(alice, UUID.randomUUID(), 1300).join(); // il lui reste 200 sur le compte et 300 sur le livret

        long t = System.currentTimeMillis();
        assertEquals(-1, eco.loans.unlisted(id, t, 600_000L).join());               // premiere constatation : on attend
        assertEquals(-1, eco.loans.unlisted(id, t + 60_000L, 600_000L).join());     // trop tot
        assertEquals(500, eco.loans.unlisted(id, t + 700_000L, 600_000L).join());   // confirme : reprise
        assertEquals(0, bal(alice));
        assertEquals(0, eco.savings.livret(alice.id()).join().orElseThrow().balance());
        LoanManager.Loan l = eco.loans.get(boss, id).join();
        assertEquals("RECOVERED", l.status());
        assertEquals(1000, l.loss());
        assertEquals(1000, bankBal());
        noBalanceProblem();
    }

    @Test
    void whitelistAlertIsForgottenWhenThePlayerIsBack() {
        long id = eco.loans.offer(boss, bob.id(), 500, 5, 0).join();
        eco.loans.accept(bob, id).join();
        long t = System.currentTimeMillis();
        assertEquals(-1, eco.loans.unlisted(id, t, 600_000L).join());
        eco.loans.listed(id).join();
        assertEquals(-1, eco.loans.unlisted(id, t + 700_000L, 600_000L).join()); // nouvelle premiere constatation
        assertEquals("ACTIVE", loanOf(bob).status());
    }

    @Test
    void refusedOfferAndCancelledOffer() {
        long id = eco.loans.offer(boss, bob.id(), 500, 5, 500).join();
        eco.loans.refuse(bob, id).join();
        assertEquals("BAD_STATE", code(() -> eco.loans.accept(bob, id).join()));
        long id2 = eco.loans.offer(boss, bob.id(), 500, 5, 500).join();
        eco.loans.cancel(boss, id2).join();
        assertTrue(eco.loans.mine(bob.id()).join().isEmpty());
        assertEquals(2000, bankBal());
    }
}
