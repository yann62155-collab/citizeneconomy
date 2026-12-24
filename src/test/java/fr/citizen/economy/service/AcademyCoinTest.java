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

class AcademyCoinTest {
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor banker = new Actor(UUID.randomUUID(), "Banquier", false);
    final Actor rector = new Actor(UUID.randomUUID(), "Recteur", false);
    final Actor student = new Actor(UUID.randomUUID(), "Eleve", false);
    final Actor other = new Actor(UUID.randomUUID(), "Passant", false);
    long bank, academy;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, banker, rector, student, other)) eco.players.touch(a).join();
        eco.companies.submitRequest(banker, "Banque Royale", "La banque", "Banque", "BAN").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        bank = eco.companies.companiesOf(banker.id()).join().get(0).id();
        eco.companies.submitRequest(rector, "Académie Royale", "L'école", "Enseignement", "ACA").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        academy = eco.companies.companiesOf(rector.id()).join().get(0).id();
        eco.academy.addStudent(rector, academy, student.id(), student.name()).join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); } catch (EconomyException e) { return e.code(); }
        throw new AssertionError("aucune erreur levée");
    }

    @Test
    void onlyStudentsEarnOneCoinPerHourOfPlay() {
        long t = System.currentTimeMillis();
        int coins = 0;
        for (int m = 0; m < 150; m++) coins += eco.academyCoins.minute(List.of(student.id(), other.id()), t + m * 60_000L).join().size();
        assertEquals(2, coins); // 150 minutes : 2 pieces, 30 minutes d'avance
        AcademyCoinManager.Progress p = eco.academyCoins.progress(student.id()).join();
        assertEquals(30, p.minutes());
        assertEquals(2, p.coinsTotal());
        assertNull(eco.academyCoins.progress(other.id()).join());
        eco.academy.removeStudent(rector, academy, student.id()).join();
        for (int m = 0; m < 60; m++) assertTrue(eco.academyCoins.minute(List.of(student.id()), t).join().isEmpty());
    }

    @Test
    void bankerBuysCoinsAndTheBankReceives22EachCreatedMoney() {
        assertEquals("FORBIDDEN", code(() -> eco.academyCoins.buyback(other, 3, UUID.randomUUID()).join()));
        assertFalse(eco.academyCoins.canBuy(other).join());
        assertTrue(eco.academyCoins.canBuy(banker).join());
        UUID tx = UUID.randomUUID();
        assertEquals(66, eco.academyCoins.buyback(banker, 3, tx).join());
        assertEquals(0, eco.academyCoins.buyback(banker, 3, tx).join()); // rejoue : rien de plus
        assertEquals(66, eco.bank.businessBalance(banker, bank).join());
        assertEquals("BAD_AMOUNT", code(() -> eco.academyCoins.buyback(banker, 0, UUID.randomUUID()).join()));
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
    }
}
