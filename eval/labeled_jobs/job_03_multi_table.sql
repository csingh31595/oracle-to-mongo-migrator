CREATE OR REPLACE PROCEDURE fulfill_order(p_order_id IN NUMBER, p_sku IN VARCHAR2) AS
BEGIN
  UPDATE inventory SET qty_on_hand = qty_on_hand - 1 WHERE sku = p_sku;
  UPDATE orders SET status = 'FULFILLED' WHERE order_id = p_order_id;
  DELETE FROM reservations WHERE order_id = p_order_id;
  COMMIT;
END;
