CREATE OR REPLACE PROCEDURE insert_new_order(p_customer_id IN NUMBER) AS
  v_order_id NUMBER;
BEGIN
  v_order_id := order_seq.NEXTVAL;
  INSERT INTO orders (order_id, customer_id, created_date, status)
  VALUES (v_order_id, p_customer_id, SYSDATE, 'NEW');
  COMMIT;
END;
