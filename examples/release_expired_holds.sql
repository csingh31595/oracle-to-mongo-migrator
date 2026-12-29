CREATE OR REPLACE PROCEDURE release_expired_holds(
    p_as_of    IN DATE,
    p_fee_rate IN NUMBER DEFAULT 0.1
) AS
    CURSOR c_holds IS
        SELECT hold_id, sku, customer_id, quantity, deposit, expires_at
          FROM holds
         WHERE status = 'HELD'
           AND expires_at < p_as_of
         ORDER BY expires_at, hold_id
           FOR UPDATE SKIP LOCKED;

    e_bad_stock EXCEPTION;

    l_reserved stock.reserved%TYPE;
    l_refund   NUMBER(10,2);
    l_released PLS_INTEGER := 0;
    l_skipped  PLS_INTEGER := 0;
    l_detail   release_log.detail%TYPE;
BEGIN
    FOR h IN c_holds LOOP
        SAVEPOINT before_hold;
        BEGIN
            UPDATE holds SET status = 'EXPIRED' WHERE hold_id = h.hold_id;

            SELECT reserved INTO l_reserved
              FROM stock
             WHERE sku = h.sku
               FOR UPDATE;

            IF l_reserved < h.quantity THEN
                RAISE e_bad_stock;
            END IF;

            UPDATE stock
               SET reserved = reserved - h.quantity,
                   available = available + h.quantity
             WHERE sku = h.sku;

            l_refund := h.deposit * (1 - p_fee_rate);

            IF l_refund > 0 THEN
                INSERT INTO refunds (refund_id, hold_id, customer_id, amount, created_on)
                VALUES (refund_seq.NEXTVAL, h.hold_id, h.customer_id, l_refund,
                        ADD_MONTHS(TRUNC(p_as_of), 1));
            END IF;

            l_released := l_released + 1;
        EXCEPTION
            WHEN e_bad_stock OR NO_DATA_FOUND THEN
                ROLLBACK TO before_hold;
                l_skipped := l_skipped + 1;
                l_detail := SUBSTR(l_detail || h.sku || ',', 1, 200);
        END;
    END LOOP;

    INSERT INTO release_log (log_id, run_on, released, skipped, detail)
    VALUES (release_log_seq.NEXTVAL, p_as_of, l_released, l_skipped, l_detail);

    COMMIT;
END release_expired_holds;
/
