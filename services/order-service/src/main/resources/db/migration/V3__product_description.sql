-- A short shop-window description. Optional, so older rows and older clients keep working.
-- The catalogue itself (names, prices, descriptions, stock) is loaded from seed/catalogue.json by scripts/seed-demo.sh.
ALTER TABLE product ADD COLUMN description VARCHAR(500);
