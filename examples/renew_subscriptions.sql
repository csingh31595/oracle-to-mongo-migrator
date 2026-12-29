CREATE OR REPLACE PROCEDURE renew_subscriptions(
    p_run_date IN DATE,
    p_dry_run  IN VARCHAR2 DEFAULT 'N'
) AS
    CURSOR c_due IS
        SELECT s.sub_id, s.account_id, s.plan_code, s.end_date,
               DECODE(s.discount_type, NULL, 1, 'LOYAL', 0.9, 'STAFF', 0.5, 1) AS price_rate,
               p.term_months, p.monthly_price
          FROM subscriptions s
          JOIN plans p ON p.plan_code = s.plan_code
         WHERE s.status = 'ACTIVE'
           AND NVL(s.auto_renew, 'Y') <> 'N'
           AND s.end_date <= LAST_DAY(p_run_date)
           AND s.account_id NOT IN (SELECT a.referred_by FROM accounts a WHERE a.credit < 0)
         ORDER BY s.account_id, s.end_date, s.sub_id;

    e_no_credit_row EXCEPTION;

    l_amount  NUMBER(12,2);
    l_credit  accounts.credit%TYPE;
    l_used    NUMBER(12,2);
    l_new_end DATE;
    l_run_id  NUMBER;
    l_renewed PLS_INTEGER := 0;
    l_failed  PLS_INTEGER := 0;
    l_note    job_runs.note%TYPE := '';

    FUNCTION term_price(p_monthly NUMBER, p_months NUMBER, p_rate NUMBER) RETURN NUMBER IS
        l_gross NUMBER := p_monthly * p_months;
    BEGIN
        RETURN ROUND(l_gross * p_rate - TRUNC(p_months / 12) * p_monthly / 3, 2);
    END;
BEGIN
    INSERT INTO job_runs (run_id, run_date, renewed, failed)
    VALUES (job_run_seq.NEXTVAL, TRUNC(p_run_date), 0, 0)
    RETURNING run_id INTO l_run_id;

    FOR r IN c_due LOOP
        SAVEPOINT before_sub;
        BEGIN
            l_amount := term_price(r.monthly_price, r.term_months, r.price_rate);
            l_new_end := ADD_MONTHS(r.end_date, r.term_months);

            BEGIN
                SELECT NVL(credit, 0) INTO l_credit
                  FROM accounts
                 WHERE account_id = r.account_id
                   FOR UPDATE;
            EXCEPTION
                WHEN NO_DATA_FOUND THEN
                    RAISE e_no_credit_row;
            END;

            l_used := GREATEST(LEAST(l_credit, l_amount), 0);

            UPDATE accounts SET credit = l_credit - l_used WHERE account_id = r.account_id;

            UPDATE subscriptions SET end_date = l_new_end
             WHERE sub_id = r.sub_id AND end_date = r.end_date;

            IF SQL%ROWCOUNT = 0 THEN
                ROLLBACK TO before_sub;
                CONTINUE;
            END IF;

            IF l_amount - l_used > 0 THEN
                INSERT INTO invoices (invoice_id, sub_id, account_id, amount, due_date, created_at)
                VALUES (invoice_seq.NEXTVAL, r.sub_id, r.account_id, l_amount - l_used,
                        p_run_date + 14, SYSTIMESTAMP);
            END IF;

            l_renewed := l_renewed + 1;
        EXCEPTION
            WHEN e_no_credit_row THEN
                ROLLBACK TO before_sub;
                l_failed := l_failed + 1;
                l_note := SUBSTR(l_note || r.sub_id || ';', 1, 400);
        END;
    END LOOP;

    UPDATE subscriptions SET status = 'EXPIRED'
     WHERE status = 'ACTIVE'
       AND auto_renew = 'N'
       AND end_date < p_run_date;

    UPDATE job_runs SET renewed = l_renewed, failed = l_failed, note = l_note
     WHERE run_id = l_run_id;

    IF p_dry_run = 'Y' THEN
        ROLLBACK;
    ELSE
        COMMIT;
    END IF;
END renew_subscriptions;
/
