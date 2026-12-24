package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletionException;

import static org.junit.jupiter.api.Assertions.*;

class HouseTest {
    static final long WEEK = 7L * 86_400_000L;
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor agentBoss = new Actor(UUID.randomUUID(), "Agent", false);
    final Actor bob = new Actor(UUID.randomUUID(), "Bob", false);
    final Actor eve = new Actor(UUID.randomUUID(), "Eve", false);
    long agency;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, agentBoss, bob, eve)) eco.players.touch(a).join();
        eco.companies.submitRequest(agentBoss, "Agence du Port", "Locations", "Immobilier", "IMM").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        agency = eco.companies.companiesOf(agentBoss.id()).join().get(0).id();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); } catch (EconomyException e) { return e.code(); }
        throw new AssertionError("aucune erreur levée");
    }

    long house() {
        return eco.houses.create(admin, "Maison du port", "minecraft:overworld", 10, 60, 10, 0, 70, 0, 5, 61, 0).join();
    }

    @Test
    void onlyAdminsCreateAndZonesCannotOverlap() {
        assertEquals("FORBIDDEN", code(() -> eco.houses.create(bob, "X", "minecraft:overworld", 0, 0, 0, 1, 1, 1, 0, 0, 0).join()));
        long id = house();
        assertEquals("OVERLAP", code(() -> eco.houses.create(admin, "Voisine", "minecraft:overworld", 5, 65, 5, 20, 70, 20, 6, 65, 5).join()));
        HouseManager.House h = eco.houses.all().join().get(0);
        assertEquals(id, h.id());
        assertTrue(h.contains("minecraft:overworld", 3, 65, 3));
        assertFalse(h.contains("minecraft:the_nether", 3, 65, 3));
        assertTrue(h.isDoor("minecraft:overworld", 5, 62, 0)); // moitie haute de la porte
        assertEquals("FORBIDDEN", code(() -> eco.houses.forAgency(bob, agency).join()));
        assertEquals(1, eco.houses.forAgency(agentBoss, agency).join().size());
    }

    @Test
    void offerAcceptWeeklyRentAndUnpaidRentFreesTheHouse() {
        long id = house();
        eco.bank.deposit(bob, UUID.randomUUID(), 250).join();
        eco.houses.offer(agentBoss, agency, id, bob.id(), 100).join();
        assertEquals("BAD_STATE", code(() -> eco.houses.offer(agentBoss, agency, id, eve.id(), 100).join()));
        assertEquals("BAD_STATE", code(() -> eco.houses.accept(eve, id).join()));
        HouseManager.House h = eco.houses.accept(bob, id).join();
        assertEquals("RENTED", h.status());
        assertEquals(150, eco.bank.personalBalance(bob).join());
        assertEquals(100, eco.bank.businessBalance(agentBoss, agency).join());

        eco.houses.placed(id, 3, 65, 3).join();
        assertEquals(1, eco.houses.placedBlocks().join().get(id).size());

        long now = System.currentTimeMillis();
        eco.houses.collect(now).join();                       // point de depart
        eco.houses.collect(h.paidUntil() + 60_000L).join();    // samedi 22 h : loyer preleve
        assertEquals(50, eco.bank.personalBalance(bob).join());
        assertEquals("RENTED", eco.houses.mine(bob.id()).join().get(0).status());
        eco.houses.collect(h.paidUntil() + WEEK + 60_000L).join(); // samedi suivant : 50 < 100, impaye
        assertTrue(eco.houses.mine(bob.id()).join().isEmpty());
        assertEquals("FREE", eco.houses.all().join().get(0).status());
        assertNull(eco.houses.placedBlocks().join().get(id)); // ce qu'il a pose fait partie de la maison
        assertEquals(200, eco.bank.businessBalance(agentBoss, agency).join());
        assertEquals(List.of(), eco.transactions.verifyBalances().join());
    }

    @Test
    void tenantLeavesAndAgencyEndsOffers() {
        long id = house();
        eco.houses.offer(agentBoss, agency, id, bob.id(), 10).join();
        eco.houses.end(agentBoss, agency, id).join();
        assertEquals("FREE", eco.houses.all().join().get(0).status());
        eco.houses.offer(agentBoss, agency, id, bob.id(), 10).join();
        eco.houses.refuse(bob, id).join();
        eco.bank.deposit(bob, UUID.randomUUID(), 10).join();
        eco.houses.offer(agentBoss, agency, id, bob.id(), 10).join();
        eco.houses.accept(bob, id).join();
        eco.houses.leave(bob, id).join();
        assertEquals("FREE", eco.houses.all().join().get(0).status());
    }

    @Test
    void boundaryIsSaturdayTenPm() {
        ZoneId z = ZoneId.of("Europe/Paris");
        long b = HouseManager.lastBoundary(System.currentTimeMillis(), z);
        java.time.ZonedDateTime t = java.time.Instant.ofEpochMilli(b).atZone(z);
        assertEquals(java.time.DayOfWeek.SATURDAY, t.getDayOfWeek());
        assertEquals(22, t.getHour());
        assertEquals(WEEK, HouseManager.nextBoundary(System.currentTimeMillis(), z) - b, 3_600_000L); // a l'heure d'ete pres
    }
}
