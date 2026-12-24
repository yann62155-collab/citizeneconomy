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

class GradeTest {
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor boss = new Actor(UUID.randomUUID(), "Forgeron", false);
    final Actor worker = new Actor(UUID.randomUUID(), "Ouvrier", false);
    final Actor other = new Actor(UUID.randomUUID(), "Passant", false);
    long forge;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, boss, worker, other)) eco.players.touch(a).join();
        eco.companies.submitRequest(boss, "Forge du Roi", "Armes", "Forge", "FOR").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        forge = eco.companies.companiesOf(boss.id()).join().get(0).id();
        eco.employees.hire(boss, forge, worker.id(), worker.name(), 0).join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); } catch (EconomyException e) { return e.code(); }
        throw new AssertionError("aucune erreur levée");
    }

    String[] row(Actor a) { return db.read(c -> GradeManager.forPlayer(c, a.id())).join().get(0); }

    @Test
    void newHireIsApprenticeAndOnlyTheThreeGradesExist() {
        assertEquals("0", row(worker)[1]);
        assertEquals("BAD_GRADE", code(() -> eco.employees.setGrade(boss, forge, worker.id(), "Forgeron 2").join()));
        eco.employees.setGrade(boss, forge, worker.id(), "confirme").join();
        assertEquals("2", row(worker)[1]);
        eco.employees.setGrade(boss, forge, worker.id(), "Employé").join();
        assertEquals("1", row(worker)[1]);
        assertEquals("2", row(boss)[1]); // patron : tout
        assertEquals("BAD_GRADE", code(() -> eco.employees.setGrade(admin, forge, boss.id(), "Apprenti").join()));
        assertEquals("Employé (70 %)", GradeManager.label("EMPLOYEE", "Employé"));
    }

    @Test
    void bossChoosesItemsWithin30And70Percent() {
        assertEquals("0", row(worker)[4]); // rien choisi : aucun grade bride
        for (int i = 0; i < 3; i++) eco.grades.setItem(boss, forge, "minecraft:item" + i, "APPRENTI", 10).join();
        assertEquals("GRADE_FULL", code(() -> eco.grades.setItem(boss, forge, "minecraft:item9", "APPRENTI", 10).join()));
        for (int i = 3; i < 7; i++) eco.grades.setItem(boss, forge, "minecraft:item" + i, "EMPLOYE", 10).join();
        assertEquals("GRADE_FULL", code(() -> eco.grades.setItem(boss, forge, "minecraft:item8", "EMPLOYE", 10).join()));
        eco.grades.setItem(boss, forge, "minecraft:item0", "EMPLOYE", 10).join();   // apprenti -> employe : meme total
        assertEquals("GRADE_FULL", code(() -> eco.grades.setItem(boss, forge, "minecraft:item9", "APPRENTI", 10).join())); // 70 % atteints
        assertEquals(7, eco.grades.items(boss, forge).join().size());
        assertEquals("FORBIDDEN", code(() -> eco.grades.setItem(worker, forge, "minecraft:item1", "CONFIRME", 10).join()));
        eco.grades.setItem(boss, forge, "minecraft:item1", "CONFIRME", 10).join();
        String[] r = row(worker);
        assertEquals("1", r[4]);
        assertFalse(r[2].contains("minecraft:item1,") || r[2].endsWith("minecraft:item1"));
    }

    @Test
    void professionShowsGradeAndTrade() {
        assertEquals("Maître forgeron", eco.census.autoProfession(boss.id()).join());
        assertEquals("Apprenti forgeron", eco.census.autoProfession(worker.id()).join());
        eco.employees.setGrade(boss, forge, worker.id(), "Employé").join();
        assertEquals("Forgeron", eco.census.autoProfession(worker.id()).join());
        eco.employees.setGrade(boss, forge, worker.id(), "Confirmé").join();
        assertEquals("Forgeron confirmé", eco.census.autoProfession(worker.id()).join());
        eco.employees.promoteToManager(boss, forge, worker.id()).join();
        assertEquals("Gérant forgeron", eco.census.autoProfession(worker.id()).join());
        assertEquals("Apprenti tavernier", CensusManager.title("Taverne", "TAV", "EMPLOYEE", "Apprenti"));
        assertEquals("Agent immobilier confirmé", CensusManager.title("", "IMM", "EMPLOYEE", "Confirmé"));
        assertEquals("Mercenaire", CensusManager.title("Mercenaire", "", "EMPLOYEE", "Apprenti"));
    }

    @Test
    void shiftsAreCountedAndClosedOnLogout() {
        assertEquals("FORBIDDEN", code(() -> eco.grades.start(other, forge).join()));
        assertEquals("NOT_ON_DUTY", code(() -> eco.grades.end(worker, forge).join()));
        eco.grades.start(worker, forge).join();
        assertEquals("ALREADY", code(() -> eco.grades.start(worker, forge).join()));
        assertTrue(eco.grades.onDuty(worker.id(), forge).join());
        long later = System.currentTimeMillis() + 2 * 3600_000L;
        GradeManager.Hours h = eco.grades.hours(boss, forge, later).join().get(worker.id());
        assertTrue(h.onDuty());
        assertTrue(h.periodMillis() > 0 || h.monthMillis() > 0);
        assertEquals(1, eco.grades.endAll(worker.id(), System.currentTimeMillis()).join());
        assertFalse(eco.grades.onDuty(worker.id(), forge).join());
    }
}
