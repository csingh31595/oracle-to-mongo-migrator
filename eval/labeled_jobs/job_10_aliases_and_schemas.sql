CREATE OR REPLACE PROCEDURE ship_order(p_order_id IN NUMBER, p_sku IN VARCHAR2) AS
BEGIN
  UPDATE app.stock s SET s.qty_on_hand = s.qty_on_hand - 1 WHERE s.sku = p_sku;
  UPDATE app.orders o SET o.status = 'SHIPPED' WHERE o.order_id = p_order_id;
  INSERT INTO
    app.shipments (order_id, sku) VALUES (p_order_id, p_sku);
  DELETE app.reservations r WHERE r.order_id = p_order_id;
  COMMIT;
END;
