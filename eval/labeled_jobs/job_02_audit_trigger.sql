CREATE OR REPLACE TRIGGER orders_audit_trg
AFTER UPDATE OF status ON orders
FOR EACH ROW
DECLARE
  PRAGMA AUTONOMOUS_TRANSACTION;
BEGIN
  IF :NEW.status != :OLD.status THEN
    INSERT INTO order_status_audit (order_id, old_status, new_status, changed_at)
    VALUES (:NEW.order_id, :OLD.status, :NEW.status, SYSDATE);
    COMMIT;
  END IF;
END;
