CREATE OR REPLACE PROCEDURE apply_order_discount(p_order_id IN NUMBER) AS
  v_discount_pct NUMBER;
BEGIN
  v_discount_pct := pkg_pricing_rules.calculate_discount(p_order_id);
  UPDATE orders SET discount_pct = v_discount_pct WHERE order_id = p_order_id;
  COMMIT;
END;
