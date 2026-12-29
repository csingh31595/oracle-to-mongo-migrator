CREATE TABLE orders (
    order_id     NUMBER PRIMARY KEY,
    customer_id  NUMBER,
    region       VARCHAR2(10),
    status       VARCHAR2(20),
    order_date   DATE,
    total_amount NUMBER(12,2),
    coupon_code  VARCHAR2(20)
)
/
CREATE TABLE settlements (
    settlement_id NUMBER PRIMARY KEY,
    order_id      NUMBER,
    net_amount    NUMBER(10,2),
    settled_on    DATE
)
/
CREATE TABLE customer_balances (
    customer_id NUMBER PRIMARY KEY,
    balance     NUMBER(14,2)
)
/
CREATE TABLE settlement_errors (
    error_id  NUMBER PRIMARY KEY,
    order_id  NUMBER,
    message   VARCHAR2(4000),
    logged_at TIMESTAMP
)
/
CREATE SEQUENCE settlement_seq
/
CREATE SEQUENCE error_seq
/
-- Stand-in for the real package, whose source is unknown. The Java side of the
-- comparison uses the same formula.
CREATE OR REPLACE PACKAGE fee_pkg AS
    FUNCTION calculate_fee(p_customer_id NUMBER, p_total NUMBER) RETURN NUMBER;
END fee_pkg;
/
CREATE OR REPLACE PACKAGE BODY fee_pkg AS
    FUNCTION calculate_fee(p_customer_id NUMBER, p_total NUMBER) RETURN NUMBER IS
    BEGIN
        IF p_customer_id = 999 THEN
            RAISE_APPLICATION_ERROR(-20999, 'fee failed');
        END IF;
        RETURN p_total * 0.0123456;
    END;
END fee_pkg;
/
