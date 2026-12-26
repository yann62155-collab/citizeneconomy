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

class AcademyRobeTest {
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
    void newStudentGetsGreyRobeOnce() {
        assertEquals("grise", eco.academy.pendingRobes(List.of(student.id(), other.id())).join().get(student.id()));
        assertFalse(eco.academy.pendingRobes(List.of(other.id())).join().containsKey(other.id()));
        eco.academy.robeGiven(student.id(), "grise").join();
        assertTrue(eco.academy.pendingRobes(List.of(student.id())).join().isEmpty());
    }

    @Test
    void houseReplacesGreyRobeAndIsKeptAfterLeaving() {
        eco.academy.robeGiven(student.id(), "grise").join();
        long fox = eco.academy.createHouse(rector, academy, "Maison du Renard Ardent", "#B03A2E").join();
        eco.academy.setHouse(rector, academy, student.id(), fox).join();
        assertEquals("renard", eco.academy.pendingRobes(List.of(student.id())).join().get(student.id()));
        eco.academy.robeGiven(student.id(), "renard").join();
        eco.academy.removeStudent(rector, academy, student.id()).join();
        assertTrue(eco.academy.pendingRobes(List.of(student.id())).join().isEmpty());
        // de retour a l'Academie : il garde la robe de sa maison
        eco.academy.addStudent(rector, academy, student.id(), student.name()).join();
        assertTrue(eco.academy.pendingRobes(List.of(student.id())).join().isEmpty());
    }

    @Test
    void robeFromHouseNameOrColor() {
        assertEquals("renard", AcademyManager.robeFor("Maison du Renard Ardent", "#000000"));
        assertEquals("hibou", AcademyManager.robeFor("Maison du Hibou Lunaire", null));
        assertEquals("cerf", AcademyManager.robeFor("Maison du Cerf d'Ambre", "#C9A24A"));
        assertEquals("renard", AcademyManager.robeFor("Les Braises", "#C0392B"));
        assertEquals("hibou", AcademyManager.robeFor("Les Étoiles", "#2E5BBA"));
        assertEquals("cerf", AcademyManager.robeFor("Les Feuilles", "#E67E22"));
        assertEquals("grise", AcademyManager.robeFor("Les Ombres", "#777777"));
        assertEquals("grise", AcademyManager.robeFor("Inconnue", "pas une couleur"));
    }

    @Test
    void studentStatusForMetiers() throws Exception {
        assertTrue(db.read(c -> AcademyCoinManager.isStudent(c, student.id())).join());
        assertFalse(db.read(c -> AcademyCoinManager.isStudent(c, other.id())).join());
    }
}
