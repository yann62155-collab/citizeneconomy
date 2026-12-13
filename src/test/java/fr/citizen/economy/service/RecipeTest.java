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

class RecipeTest {
    @TempDir Path tmp;
    Database db;
    Economy eco;
    final Actor admin = new Actor(UUID.randomUUID(), "Roi", true);
    final Actor boss = new Actor(UUID.randomUUID(), "Patron", false);
    final Actor worker = new Actor(UUID.randomUUID(), "Employe", false);
    long cid, farine, eau, pain;

    @BeforeEach
    void setUp() throws Exception {
        db = new Database(tmp.resolve("t.db"), tmp.resolve("b"));
        db.open();
        eco = new Economy(db, s -> { });
        for (Actor a : List.of(admin, boss, worker)) eco.players.touch(a).join();
        eco.companies.submitRequest(boss, "Boulangerie", "Du pain", "Boulangerie", "TAV").join();
        eco.companies.accept(admin, eco.companies.pendingRequests(admin).join().get(0).id(), "ok").join();
        cid = eco.companies.companiesOf(boss.id()).join().get(0).id();
        eco.employees.hire(boss, cid, worker.id(), worker.name(), 0).join();
        farine = eco.stock.create(boss, cid, "FAR", "Farine", 10, 6, 100, 0).join();
        eau = eco.stock.create(boss, cid, "EAU", "Eau", 2, 1, 50, 0).join();
        pain = eco.stock.create(boss, cid, "PAIN", "Pain", 30, 0, 0, 0).join();
    }

    @AfterEach
    void tearDown() { db.close(); }

    static String code(Runnable r) {
        try { r.run(); } catch (CompletionException ce) { return ((EconomyException) ce.getCause()).code(); }
        throw new AssertionError("aucune erreur levée");
    }

    long recipe() {
        long r = eco.recipes.create(boss, cid, "Pain de campagne", "PAIN", 4).join();
        eco.recipes.setIngredient(boss, r, "FAR", 5).join();
        eco.recipes.setIngredient(boss, r, "eau", 2).join(); // reference insensible a la casse
        return r;
    }

    @Test
    void craftConsumesIngredientsAndKeepsStockValue() {
        long r = recipe();
        long valueBefore = eco.stock.get(boss, farine).join().value() + eco.stock.get(boss, eau).join().value();
        assertEquals(8, eco.recipes.craft(boss, r, 2).join());
        assertEquals(90, eco.stock.get(boss, farine).join().stock());
        assertEquals(46, eco.stock.get(boss, eau).join().stock());
        StockManager.Product p = eco.stock.get(boss, pain).join();
        assertEquals(8, p.stock());
        // cout de 2 fabrications : 2*(5*6 + 2*1) = 64 écus pour 8 pains -> 8 écus l'unite
        assertEquals(8, p.cost());
        long valueAfter = eco.stock.get(boss, farine).join().value() + eco.stock.get(boss, eau).join().value() + p.value();
        assertEquals(valueBefore, valueAfter);
        // la comptabilite ne voit ni perte ni gain
        AccountingManager.Report rep = new AccountingManager(db).report(boss, cid, 0, Long.MAX_VALUE / 2).join();
        assertEquals(0, rep.salesRevenue());
        assertEquals(List.of(), eco.recipes.get(boss, r).join().ingredients().stream().filter(i -> i.qty() <= 0).toList());
    }

    @Test
    void notEnoughStockChangesNothing() {
        long r = recipe();
        assertEquals("OUT_OF_STOCK", code(() -> eco.recipes.craft(boss, r, 21).join())); // 105 farines pour 100
        assertEquals(100, eco.stock.get(boss, farine).join().stock());
        assertEquals(50, eco.stock.get(boss, eau).join().stock());
        assertEquals(0, eco.stock.get(boss, pain).join().stock());
        assertEquals(20, eco.recipes.get(boss, r).join().craftable());
    }

    @Test
    void permissionsAndValidation() {
        long r = recipe();
        assertEquals("FORBIDDEN", code(() -> eco.recipes.craft(worker, r, 1).join()));
        assertEquals("FORBIDDEN", code(() -> eco.recipes.create(worker, cid, "Autre", "PAIN", 1).join()));
        assertEquals("NOT_FOUND", code(() -> eco.recipes.setIngredient(boss, r, "NOPE", 1).join()));
        assertEquals("BAD_INGREDIENT", code(() -> eco.recipes.setIngredient(boss, r, "PAIN", 1).join()));
        assertEquals("BAD_QTY", code(() -> eco.recipes.setIngredient(boss, r, "FAR", 0).join()));
        assertEquals("NAME_TAKEN", code(() -> eco.recipes.create(boss, cid, "pain de campagne", "PAIN", 1).join()));
        assertEquals("BAD_QTY", code(() -> eco.recipes.craft(boss, r, 0).join()));
        long empty = eco.recipes.create(boss, cid, "Vide", "PAIN", 1).join();
        assertEquals("RECIPE_EMPTY", code(() -> eco.recipes.craft(boss, empty, 1).join()));
        eco.recipes.setActive(boss, r, false).join();
        assertEquals("RECIPE_OFF", code(() -> eco.recipes.craft(boss, r, 1).join()));
        // lecture seule pour un employe sans droit de stock : refus aussi
        assertEquals("FORBIDDEN", code(() -> eco.recipes.list(worker, cid).join()));
    }

    @Test
    void ingredientQuantityIsReplacedAndDeleteRemovesTheRecipe() {
        long r = recipe();
        eco.recipes.setIngredient(boss, r, "FAR", 3).join();
        assertEquals(3, eco.recipes.get(boss, r).join().ingredients().stream().filter(i -> i.sku().equals("FAR")).findFirst().orElseThrow().qty());
        eco.recipes.removeIngredient(boss, r, eau).join();
        assertEquals(1, eco.recipes.get(boss, r).join().ingredients().size());
        eco.recipes.delete(boss, r).join();
        assertEquals("NOT_FOUND", code(() -> eco.recipes.get(boss, r).join()));
        assertEquals(0, eco.recipes.list(boss, cid).join().size());
    }
}
