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

class ServiceRequestTest {
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor boss = new Actor(UUID.randomUUID(), "PatronPseudo", false);
    final Actor clerk = new Actor(UUID.randomUUID(), "EmployePseudo", false);
    final Actor hunter = new Actor(UUID.randomUUID(), "ChasseurPseudo", false);
    final Actor miner = new Actor(UUID.randomUUID(), "MineurPseudo", false);
    long cid;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, boss, clerk, hunter, miner)) eco.players.touch(a).join();
        eco.census.adminSet(admin, boss.id(), "Gaston", "Forge", "45", "").join();
        eco.census.adminSet(admin, hunter.id(), "Hugo", "Chasse", "25", "").join();
        eco.companies.submitRequest(boss, "Forge Royale", "Armes", "Forge", "FOR").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        cid = eco.companies.companiesOf(boss.id()).join().get(0).id();
        eco.employees.hire(boss, cid, clerk.id(), clerk.name(), 0).join();
        fund(1000);
    }

    @AfterEach
    void tearDown() { db.close(); }

    void fund(long amount) {
        eco.transactions.execute(new TxRequest(UUID.randomUUID(), TxType.ADJUSTMENT, amount, AccountRef.cash(), AccountRef.business(cid), "fonds", boss.id())).join();
    }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); }
        throw new AssertionError("aucune erreur levée");
    }

    long request(long reward) { return eco.services.create(boss, cid, "minecraft:iron_ore", "Iron Ore", 64, reward, "pour la forge").join(); }

    long business() { return eco.bank.businessBalance(boss, cid).join(); }

    @Test
    void fullCycleAcceptBringValidateAndPay() {
        long id = request(300);
        assertEquals(List.of(id), eco.services.listOpen(hunter, "iron", 10, 0).join().stream().map(ServiceManager.Request::id).toList());
        assertEquals(List.of(), eco.services.listOpen(hunter, "diamant", 10, 0).join());
        ServiceManager.Request r = eco.services.accept(hunter, id).join();
        assertEquals("ACCEPTED", r.status());
        assertEquals("Hugo Chasse", r.workerName());
        assertEquals("Gaston Forge", r.createdByName());
        // plus personne d'autre ne peut la prendre
        assertEquals("SERVICE_TAKEN", code(() -> eco.services.accept(miner, id).join()));
        assertEquals(0, eco.services.listOpen(miner, "", 10, 0).join().size());
        // le patron valide : virement de l'entreprise vers le joueur
        TxResult tx = eco.services.validate(boss, id).join();
        assertEquals(300, eco.bank.personalBalance(hunter).join());
        assertEquals(700, business());
        assertFalse(tx.replayed());
        assertEquals("PAID", eco.services.get(boss, id).join().status());
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
        // le joueur est prevenu, avec le nom RP du patron / de l'entreprise, jamais un pseudo
        String msg = eco.notifications.history(hunter.id(), 5, 0).join().get(0).message();
        assertTrue(msg.contains("Forge Royale") && msg.contains("300 écus") && !msg.contains("Pseudo"), msg);
        // une demande payee ne se rejoue pas
        assertEquals("BAD_STATE", code(() -> eco.services.validate(boss, id).join()));
        assertEquals("BAD_STATE", code(() -> eco.services.cancel(boss, id).join()));
        // comptabilite : charge « achats et services » + ecriture de journal
        AccountingManager acc = new AccountingManager(db);
        assertEquals(300, acc.report(boss, cid, 0, Long.MAX_VALUE / 2).join().invoicesPaid());
        assertTrue(acc.journal(boss, cid, 0, Long.MAX_VALUE / 2, 50).join().stream().anyMatch(j -> j.label().contains("Service n°" + id) && j.debit().startsWith("607")));
    }

    @Test
    void onlyBossesPublishAndValidateAndNotYourOwnRequest() {
        assertEquals("FORBIDDEN", code(() -> eco.services.create(clerk, cid, "minecraft:stone", "Stone", 1, 1, "").join()));
        assertEquals("FORBIDDEN", code(() -> eco.services.create(hunter, cid, "minecraft:stone", "Stone", 1, 1, "").join()));
        long id = request(100);
        assertEquals("FORBIDDEN", code(() -> eco.services.accept(boss, id).join()));       // pas sa propre demande
        eco.services.accept(hunter, id).join();
        assertEquals("FORBIDDEN", code(() -> eco.services.validate(clerk, id).join()));    // un employe ne valide pas
        assertEquals("FORBIDDEN", code(() -> eco.services.validate(hunter, id).join()));   // ni le joueur lui-meme
        assertEquals("FORBIDDEN", code(() -> eco.services.cancel(hunter, id).join()));
        assertEquals("BAD_BLOCK", code(() -> eco.services.create(boss, cid, "pas un bloc", "x", 1, 1, "").join()));
        assertEquals("BAD_QTY", code(() -> eco.services.create(boss, cid, "minecraft:stone", "Stone", 0, 1, "").join()));
        assertEquals("BAD_AMOUNT", code(() -> eco.services.create(boss, cid, "minecraft:stone", "Stone", 1, 0, "").join()));
    }

    @Test
    void theCashDeskMustCoverEveryPromisedReward() {
        request(600);
        assertEquals("INSUFFICIENT_FUNDS", code(() -> request(500)));   // 600 + 500 > 1000
        request(400);                                                      // pile 1000
        assertEquals("INSUFFICIENT_FUNDS", code(() -> request(1)));
    }

    @Test
    void failedPaymentLeavesTheRequestAcceptedUntilFundsAreBack() {
        long id = request(900);
        eco.services.accept(hunter, id).join();
        // la caisse est videe entre-temps
        eco.transactions.execute(new TxRequest(UUID.randomUUID(), TxType.ADJUSTMENT, 950, AccountRef.business(cid), AccountRef.cash(), "retrait", boss.id())).join();
        assertEquals("INSUFFICIENT_FUNDS", code(() -> eco.services.validate(boss, id).join()));
        assertEquals("ACCEPTED", eco.services.get(boss, id).join().status());
        assertEquals(0, eco.bank.personalBalance(hunter).join());
        fund(900);
        eco.services.validate(boss, id).join();
        assertEquals(900, eco.bank.personalBalance(hunter).join());
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
    }

    @Test
    void aFullBasicAccountCannotReceiveButTheRequestStaysPayable() {
        long id = request(100);
        eco.services.accept(hunter, id).join();
        eco.transactions.execute(new TxRequest(UUID.randomUUID(), TxType.ADJUSTMENT, 1950, AccountRef.cash(), AccountRef.personal(hunter.id()), "epargne", hunter.id())).join();
        assertEquals("BASIC_LIMIT", code(() -> eco.services.validate(boss, id).join()));
        assertEquals("ACCEPTED", eco.services.get(boss, id).join().status());
        assertEquals(1000, business());
    }

    @Test
    void releaseCancelAndWorkerLimit() {
        long id = request(100);
        eco.services.accept(hunter, id).join();
        eco.services.release(hunter, id).join();
        assertEquals("OPEN", eco.services.get(boss, id).join().status());
        assertEquals("FORBIDDEN", code(() -> eco.services.release(hunter, id).join()));   // plus a lui
        eco.services.accept(miner, id).join();
        eco.services.cancel(boss, id).join();
        assertEquals("CANCELLED", eco.services.get(boss, id).join().status());
        assertTrue(eco.notifications.history(miner.id(), 5, 0).join().get(0).message().contains("annulé"));
        assertEquals("SERVICE_TAKEN", code(() -> eco.services.accept(hunter, id).join()));
        // 3 services en cours au maximum par joueur
        for (int i = 0; i < ServiceManager.MAX_ACTIVE_PER_WORKER; i++) eco.services.accept(hunter, request(10)).join();
        assertEquals("SERVICE_LIMIT", code(() -> eco.services.accept(hunter, request(10)).join()));
    }

    @Test
    void ownersAreWarnedWhenAPlayerAccepts() {
        long id = request(50);
        eco.services.accept(hunter, id).join();
        String msg = eco.notifications.history(boss.id(), 5, 0).join().get(0).message();
        assertTrue(msg.contains("Hugo Chasse") && msg.contains("n°" + id) && !msg.contains("ChasseurPseudo"), msg);
    }
}
