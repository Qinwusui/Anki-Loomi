-- Only the operation identity and surviving links are needed for deterministic recovery.
CREATE TABLE IF NOT EXISTS shopping_orders (
 couple TEXT NOT NULL REFERENCES couples, id TEXT NOT NULL, actor TEXT NOT NULL REFERENCES users,
 committed INTEGER NOT NULL CHECK(committed IN (0,1)), PRIMARY KEY(couple,id)
);
CREATE TABLE IF NOT EXISTS shopping_receipts (
 couple TEXT NOT NULL, order_id TEXT NOT NULL, position INTEGER NOT NULL,
 tx TEXT UNIQUE REFERENCES finance_transactions(id) ON DELETE SET NULL,
 PRIMARY KEY(couple,order_id,position),
 FOREIGN KEY(couple,order_id) REFERENCES shopping_orders(couple,id) ON DELETE CASCADE
);
CREATE TRIGGER IF NOT EXISTS clear_shopping_orders AFTER UPDATE OF status ON couples WHEN NEW.status='archived'
 BEGIN DELETE FROM shopping_orders WHERE couple=NEW.id; END;
PRAGMA user_version=23;
