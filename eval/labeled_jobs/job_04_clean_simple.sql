CREATE OR REPLACE PROCEDURE get_order_status(p_order_id IN NUMBER, p_status OUT VARCHAR2) AS
BEGIN
  SELECT status INTO p_status FROM orders WHERE order_id = p_order_id;
END;
