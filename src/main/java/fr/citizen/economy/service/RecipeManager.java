package fr.citizen.economy.service;

import fr.citizen.economy.domain.*;
import fr.citizen.economy.persistence.Database;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * Recettes de fabrication d'une entreprise : des produits du stock sont consommes pour en produire un autre.
 * La valeur du stock est conservee : le produit fabrique entre au cout total des ingredients (cout moyen pondere),
 * donc la fabrication n'est ni un gain ni une perte en comptabilite.
 */
public final class RecipeManager {
    public static final int MAX_RECIPES = 100;
    public static final int MAX_INGREDIENTS = 12;
    public static final long MAX_PER_BATCH = 10_000L;
    public static final long MAX_TIMES = 1_000L;

    public record Ingredient(long productId, String name, String sku, long qty, long stock) { }

    public record Recipe(long id, long companyId, String name, long outputId, String outputName, String outputSku, long outputQty, boolean active,
                         List<Ingredient> ingredients) {
        /** Nombre de fabrications possibles avec le stock actuel. */
        public long craftable() {
            if (ingredients.isEmpty()) return 0;
            long m = Long.MAX_VALUE;
            for (Ingredient i : ingredients) m = Math.min(m, i.stock() / i.qty());
            return m;
        }
    }

    private final Database db;
    private final LongSupplier clock;

    public RecipeManager(Database db) { this(db, System::currentTimeMillis); }
    public RecipeManager(Database db, LongSupplier clock) { this.db = db; this.clock = clock; }

    // ------------------------------------------------------------------ lecture

    public CompletableFuture<List<Recipe>> list(Actor actor, long companyId) {
        return db.read(c -> {
            StockManager.authorizeRead(c, actor, companyId);
            List<Recipe> out = new ArrayList<>();
            for (long id : Sql.query(c, "SELECT id FROM recipes WHERE company_id = ? ORDER BY active DESC, name COLLATE NOCASE LIMIT ?", rs -> rs.getLong(1), companyId, MAX_RECIPES))
                out.add(load(c, id));
            return out;
        });
    }

    public CompletableFuture<Recipe> get(Actor actor, long recipeId) {
        return db.read(c -> {
            Recipe r = load(c, recipeId);
            StockManager.authorizeRead(c, actor, r.companyId());
            return r;
        });
    }

    static Recipe load(Connection c, long id) throws SQLException {
        var head = Sql.one(c, "SELECT r.id, r.company_id, r.name, r.output_product_id, p.name, p.sku, r.output_qty, r.active FROM recipes r "
                + "JOIN products p ON p.id = r.output_product_id WHERE r.id = ?",
                rs -> new Object[]{rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getLong(4), rs.getString(5), rs.getString(6), rs.getLong(7), rs.getInt(8) == 1}, id)
                .orElseThrow(() -> new EconomyException("NOT_FOUND", "Recette introuvable."));
        List<Ingredient> ing = Sql.query(c, "SELECT i.product_id, p.name, p.sku, i.qty, p.stock FROM recipe_ingredients i JOIN products p ON p.id = i.product_id "
                + "WHERE i.recipe_id = ? ORDER BY p.name COLLATE NOCASE", rs -> new Ingredient(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5)), id);
        return new Recipe((Long) head[0], (Long) head[1], (String) head[2], (Long) head[3], (String) head[4], (String) head[5], (Long) head[6], (Boolean) head[7], ing);
    }

    // ------------------------------------------------------------------ edition

    private static StockManager.Product bySku(Connection c, long companyId, String sku) throws SQLException {
        String code = sku == null ? "" : sku.trim();
        return Sql.one(c, StockManager.SELECT + "WHERE company_id = ? AND sku = ? COLLATE NOCASE", StockManager.MAPPER, companyId, code)
                .orElseThrow(() -> new EconomyException("NOT_FOUND", "Aucun produit avec la référence « " + code + " » (voir l'écran Stock)."));
    }

    private static void checkBatch(long qty, String what) {
        if (qty < 1 || qty > MAX_PER_BATCH) throw new EconomyException("BAD_QTY", what + " invalide (1 à " + MAX_PER_BATCH + ").");
    }

    public CompletableFuture<Long> create(Actor actor, long companyId, String name, String outputSku, long outputQty) {
        return db.write(c -> {
            PermissionManager.authorize(c, actor, companyId, Permission.MANAGE_STOCK, true);
            String n = Validation.text(name, 2, 40, "Nom de la recette");
            checkBatch(outputQty, "Quantité produite");
            StockManager.Product out = bySku(c, companyId, outputSku);
            if (Sql.scalar(c, "SELECT COUNT(*) FROM recipes WHERE company_id = ?", companyId) >= MAX_RECIPES)
                throw new EconomyException("RECIPE_LIMIT", "Trop de recettes (" + MAX_RECIPES + " maximum).");
            long now = clock.getAsLong();
            long id;
            try {
                id = Sql.insert(c, "INSERT INTO recipes(company_id,name,output_product_id,output_qty,active,created_at,updated_at) VALUES (?,?,?,?,1,?,?)",
                        companyId, n, out.id(), outputQty, now, now);
            } catch (SQLException e) {
                if (Sql.isUnique(e, "name")) throw new EconomyException("NAME_TAKEN", "Une recette porte déjà ce nom.");
                throw e;
            }
            Records.audit(c, actor.id(), "RECIPE_CREATED", "recipe", id, n + " → " + outputQty + " × " + out.name(), now);
            return id;
        });
    }

    private static Recipe editable(Connection c, Actor actor, long recipeId) throws SQLException {
        Recipe r = load(c, recipeId);
        PermissionManager.authorize(c, actor, r.companyId(), Permission.MANAGE_STOCK, true);
        return r;
    }

    public CompletableFuture<Void> update(Actor actor, long recipeId, String name, long outputQty) {
        return db.write(c -> {
            Recipe r = editable(c, actor, recipeId);
            String n = Validation.text(name, 2, 40, "Nom de la recette");
            checkBatch(outputQty, "Quantité produite");
            try {
                Sql.update(c, "UPDATE recipes SET name = ?, output_qty = ?, updated_at = ? WHERE id = ?", n, outputQty, clock.getAsLong(), recipeId);
            } catch (SQLException e) {
                if (Sql.isUnique(e, "name")) throw new EconomyException("NAME_TAKEN", "Une recette porte déjà ce nom.");
                throw e;
            }
            Records.audit(c, actor.id(), "RECIPE_UPDATED", "recipe", recipeId, n + " → " + outputQty + " × " + r.outputName(), clock.getAsLong());
            return null;
        });
    }

    public CompletableFuture<Void> setActive(Actor actor, long recipeId, boolean active) {
        return db.write(c -> {
            editable(c, actor, recipeId);
            Sql.update(c, "UPDATE recipes SET active = ?, updated_at = ? WHERE id = ?", active, clock.getAsLong(), recipeId);
            return null;
        });
    }

    public CompletableFuture<Void> delete(Actor actor, long recipeId) {
        return db.write(c -> {
            Recipe r = editable(c, actor, recipeId);
            Sql.update(c, "DELETE FROM recipe_ingredients WHERE recipe_id = ?", recipeId);
            Sql.update(c, "DELETE FROM recipes WHERE id = ?", recipeId);
            Records.audit(c, actor.id(), "RECIPE_DELETED", "recipe", recipeId, r.name(), clock.getAsLong());
            return null;
        });
    }

    /** Ajoute un ingredient, ou change sa quantite s'il y est deja. */
    public CompletableFuture<Void> setIngredient(Actor actor, long recipeId, String sku, long qty) {
        return db.write(c -> {
            Recipe r = editable(c, actor, recipeId);
            checkBatch(qty, "Quantité");
            StockManager.Product p = bySku(c, r.companyId(), sku);
            if (p.id() == r.outputId()) throw new EconomyException("BAD_INGREDIENT", "Le produit fabriqué ne peut pas être son propre ingrédient.");
            boolean known = r.ingredients().stream().anyMatch(i -> i.productId() == p.id());
            if (!known && r.ingredients().size() >= MAX_INGREDIENTS)
                throw new EconomyException("RECIPE_LIMIT", "Trop d'ingrédients (" + MAX_INGREDIENTS + " maximum).");
            Sql.update(c, "INSERT INTO recipe_ingredients(recipe_id,product_id,qty) VALUES (?,?,?) ON CONFLICT(recipe_id, product_id) DO UPDATE SET qty = excluded.qty",
                    recipeId, p.id(), qty);
            Sql.update(c, "UPDATE recipes SET updated_at = ? WHERE id = ?", clock.getAsLong(), recipeId);
            Records.audit(c, actor.id(), "RECIPE_INGREDIENT", "recipe", recipeId, qty + " × " + p.name(), clock.getAsLong());
            return null;
        });
    }

    public CompletableFuture<Void> removeIngredient(Actor actor, long recipeId, long productId) {
        return db.write(c -> {
            editable(c, actor, recipeId);
            Sql.update(c, "DELETE FROM recipe_ingredients WHERE recipe_id = ? AND product_id = ?", recipeId, productId);
            return null;
        });
    }

    // ------------------------------------------------------------------ fabrication

    /** Fabrique la recette « times » fois : tout ou rien. Retourne la quantite produite. */
    public CompletableFuture<Long> craft(Actor actor, long recipeId, long times) {
        return db.write(c -> {
            Recipe r = editable(c, actor, recipeId);
            if (!r.active()) throw new EconomyException("RECIPE_OFF", "Cette recette est désactivée.");
            if (r.ingredients().isEmpty()) throw new EconomyException("RECIPE_EMPTY", "La recette n'a aucun ingrédient.");
            if (times < 1 || times > MAX_TIMES) throw new EconomyException("BAD_QTY", "Nombre de fabrications invalide (1 à " + MAX_TIMES + ").");
            long now = clock.getAsLong();
            long total = 0;
            List<StockManager.Product> used = new ArrayList<>();
            for (Ingredient i : r.ingredients()) {
                StockManager.Product p = StockManager.product(c, i.productId());
                long need = i.qty() * times;
                if (p.stock() < need)
                    throw new EconomyException("OUT_OF_STOCK", "Il manque « " + p.name() + " » : " + need + " nécessaire(s), " + p.stock() + " en stock.");
                total += need * p.cost();
                used.add(p);
            }
            StockManager.Product out = StockManager.product(c, r.outputId());
            long made = r.outputQty() * times;
            if (out.stock() + made > StockManager.MAX_QTY) throw new EconomyException("BAD_QTY", "Stock maximum dépassé pour « " + out.name() + " ».");
            String note = "Fabrication : " + r.name() + " ×" + times;
            for (int k = 0; k < used.size(); k++) {
                StockManager.Product p = used.get(k);
                long need = r.ingredients().get(k).qty() * times;
                Sql.update(c, "UPDATE products SET stock = stock - ?, updated_at = ? WHERE id = ?", need, now, p.id());
                StockManager.movement(c, r.companyId(), p.id(), -need, "ADJUST", p.cost(), note, "craft", recipeId, actor, now);
            }
            long unit = Math.round((double) total / made);
            StockManager.receive(c, out, made, unit, note, "craft", recipeId, actor, now);
            Records.audit(c, actor.id(), "RECIPE_CRAFT", "recipe", recipeId, r.name() + " ×" + times + " → " + made + " × " + out.name(), now);
            return made;
        });
    }
}
