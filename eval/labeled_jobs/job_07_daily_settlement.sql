CREATE OR REPLACE PROCEDURE settle_daily_orders(p_region IN VARCHAR2) AS
    CURSOR c_orders IS
        SELECT ROWID AS rid, order_id, customer_id, total_amount, coupon_code
          FROM orders
         WHERE region = p_region
           AND status = 'SHIPPED'
           AND order_date >= TRUNC(SYSDATE) - 1
           FOR UPDATE SKIP LOCKED;

    TYPE t_orders IS TABLE OF c_orders%ROWTYPE;
    l_orders   t_orders;
    l_fee      NUMBER(12,4);
    l_net      NUMBER(10,2);
    l_failures PLS_INTEGER := 0;

    PROCEDURE log_error(p_order_id NUMBER, p_msg VARCHAR2) IS
        PRAGMA AUTONOMOUS_TRANSACTION;
    BEGIN
        INSERT INTO settlement_errors (error_id, order_id, message, logged_at)
        VALUES (error_seq.NEXTVAL, p_order_id, p_msg, SYSTIMESTAMP);
        COMMIT;
    END;
BEGIN
    OPEN c_orders;
    LOOP
        FETCH c_orders BULK COLLECT INTO l_orders LIMIT 500;
        EXIT WHEN l_orders.COUNT = 0;

        FOR i IN 1 .. l_orders.COUNT LOOP
            SAVEPOINT before_order;
            BEGIN
                l_fee := fee_pkg.calculate_fee(l_orders(i).customer_id, l_orders(i).total_amount);
                l_net := l_orders(i).total_amount - NVL(l_fee, 0);

                IF l_orders(i).coupon_code = '' THEN
                    l_net := ROUND(l_net, 0);
                END IF;

                INSERT INTO settlements (settlement_id, order_id, net_amount, settled_on)
                VALUES (settlement_seq.NEXTVAL, l_orders(i).order_id, l_net, SYSDATE);

                MERGE INTO customer_balances b
                USING (SELECT l_orders(i).customer_id AS customer_id FROM dual) s
                   ON (b.customer_id = s.customer_id)
                 WHEN MATCHED THEN UPDATE SET b.balance = b.balance + l_net
                 WHEN NOT MATCHED THEN INSERT (customer_id, balance)
                      VALUES (s.customer_id, l_net);

                UPDATE orders SET status = 'SETTLED' WHERE ROWID = l_orders(i).rid;
            EXCEPTION
                WHEN OTHERS THEN
                    ROLLBACK TO before_order;
                    log_error(l_orders(i).order_id, SQLERRM);
                    l_failures := l_failures + 1;
            END;
        END LOOP;
    END LOOP;
    CLOSE c_orders;

    IF l_failures > 10 THEN
        ROLLBACK;
        RAISE_APPLICATION_ERROR(-20001, 'Too many settlement failures');
    END IF;
    COMMIT;
END settle_daily_orders;
/
