CREATE OR REPLACE PROCEDURE process_stock_transfers(
  p_run_date IN DATE,
  p_max_qty  IN NUMBER DEFAULT 100
) AS
  CURSOR c_requests IS
    SELECT t.request_id, t.from_warehouse, t.to_warehouse, t.sku, t.qty, t.unit_cost
      FROM transfer_requests t
     WHERE t.status = 'PENDING'
       AND t.requested_on < TRUNC(p_run_date) + 1
     ORDER BY t.requested_on, t.request_id
       FOR UPDATE;

  e_rejected  EXCEPTION;
  l_on_hand   stock.on_hand%TYPE;
  l_value     NUMBER(12,2);
  l_total     NUMBER(12,2) := 0;
  l_moved     PLS_INTEGER := 0;
  l_rejected  PLS_INTEGER := 0;

  PROCEDURE log_error(p_request_id NUMBER, p_message VARCHAR2) IS
    PRAGMA AUTONOMOUS_TRANSACTION;
  BEGIN
    INSERT INTO transfer_errors (error_id, request_id, message, logged_on)
    VALUES (error_seq.NEXTVAL, p_request_id, SUBSTR(p_message, 1, 200), p_run_date);
    COMMIT;
  END log_error;
BEGIN
  FOR r IN c_requests LOOP
    SAVEPOINT before_request;
    BEGIN
      l_value := r.qty * r.unit_cost;

      -- Credit the destination first; a later rejection must undo this.
      MERGE INTO stock d
      USING (SELECT r.to_warehouse AS warehouse_id, r.sku AS sku FROM dual) x
         ON (d.warehouse_id = x.warehouse_id AND d.sku = x.sku)
      WHEN MATCHED THEN
        UPDATE SET d.on_hand = d.on_hand + NVL(r.qty, 0), d.updated_on = p_run_date
      WHEN NOT MATCHED THEN
        INSERT (warehouse_id, sku, on_hand, updated_on)
        VALUES (x.warehouse_id, x.sku, NVL(r.qty, 0), p_run_date);

      IF r.qty IS NULL OR r.qty <= 0 OR r.qty > p_max_qty THEN
        RAISE e_rejected;
      END IF;

      SELECT s.on_hand INTO l_on_hand
        FROM stock s
       WHERE s.warehouse_id = r.from_warehouse AND s.sku = r.sku
         FOR UPDATE;

      IF l_on_hand < r.qty THEN
        RAISE e_rejected;
      END IF;

      UPDATE stock s
         SET s.on_hand = s.on_hand - r.qty, s.updated_on = p_run_date
       WHERE s.warehouse_id = r.from_warehouse AND s.sku = r.sku;

      INSERT INTO stock_ledger
        (ledger_id, request_id, warehouse_id, sku, qty_change, value_change, created_on)
      VALUES
        (ledger_seq.NEXTVAL, r.request_id, r.from_warehouse, r.sku, -r.qty, -l_value, p_run_date);

      INSERT INTO stock_ledger
        (ledger_id, request_id, warehouse_id, sku, qty_change, value_change, created_on)
      VALUES
        (ledger_seq.NEXTVAL, r.request_id, r.to_warehouse, r.sku, r.qty, l_value, p_run_date);

      DELETE reservations v WHERE v.request_id = r.request_id;

      UPDATE transfer_requests t
         SET t.status = 'DONE', t.processed_on = p_run_date
       WHERE CURRENT OF c_requests;

      l_moved := l_moved + 1;
      l_total := l_total + NVL(l_value, 0);
    EXCEPTION
      WHEN e_rejected OR NO_DATA_FOUND THEN
        ROLLBACK TO before_request;
        UPDATE transfer_requests t
           SET t.status = 'REJECTED', t.processed_on = p_run_date
         WHERE t.request_id = r.request_id;
        l_rejected := l_rejected + 1;
        log_error(r.request_id, 'rejected: qty ' || r.qty);
    END;
  END LOOP;

  INSERT INTO transfer_runs (run_id, run_date, moved, rejected, total_value)
  VALUES (run_seq.NEXTVAL, p_run_date, l_moved, l_rejected, l_total);

  COMMIT;
EXCEPTION
  WHEN OTHERS THEN
    ROLLBACK;
    log_error(NULL, SQLERRM);
    RAISE;
END process_stock_transfers;
/
