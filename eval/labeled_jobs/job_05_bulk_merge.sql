CREATE OR REPLACE PROCEDURE sync_inventory_from_staging AS
  TYPE t_inv_tab IS TABLE OF inventory%ROWTYPE;
  v_rows t_inv_tab;
BEGIN
  SELECT * BULK COLLECT INTO v_rows FROM inventory_staging;

  MERGE INTO inventory i
  USING (SELECT * FROM inventory_staging) s
  ON (i.sku = s.sku)
  WHEN MATCHED THEN UPDATE SET i.qty_on_hand = s.qty_on_hand
  WHEN NOT MATCHED THEN INSERT (sku, qty_on_hand) VALUES (s.sku, s.qty_on_hand);

  COMMIT;
END;
