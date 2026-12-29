CREATE OR REPLACE PROCEDURE accrue_monthly_interest(p_batch_size IN NUMBER) AS
    l_daily_rate NUMBER(18, 10);
    l_interest   NUMBER(12,2);
    l_processed  NUMBER(10) := 0;
    l_skipped    NUMBER(10,0) := 0;
BEGIN
    FOR acct IN (SELECT account_id, balance, annual_rate FROM accounts WHERE status = 'OPEN') LOOP
        l_daily_rate := acct.annual_rate / 365;
        l_interest := ROUND(acct.balance * l_daily_rate * 30, 2);

        IF l_interest > 0 THEN
            UPDATE accounts SET balance = balance + l_interest WHERE account_id = acct.account_id;
            l_processed := l_processed + 1;
        ELSE
            l_skipped := l_skipped + 1;
        END IF;

        EXIT WHEN l_processed >= p_batch_size;
    END LOOP;
    COMMIT;
END accrue_monthly_interest;
/
