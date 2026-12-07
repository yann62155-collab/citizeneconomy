-- Recettes de fabrication : des produits du stock consommes pour en produire un autre (V10)
CREATE TABLE recipes (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    company_id        INTEGER NOT NULL REFERENCES companies(id),
    name              TEXT NOT NULL,
    output_product_id INTEGER NOT NULL REFERENCES products(id),
    output_qty        INTEGER NOT NULL CHECK (output_qty > 0),
    active            INTEGER NOT NULL DEFAULT 1 CHECK (active IN (0,1)),
    created_at        INTEGER NOT NULL,
    updated_at        INTEGER NOT NULL
);
CREATE UNIQUE INDEX ux_recipes_name ON recipes(company_id, name COLLATE NOCASE);

CREATE TABLE recipe_ingredients (
    recipe_id  INTEGER NOT NULL REFERENCES recipes(id),
    product_id INTEGER NOT NULL REFERENCES products(id),
    qty        INTEGER NOT NULL CHECK (qty > 0),
    PRIMARY KEY (recipe_id, product_id)
);
