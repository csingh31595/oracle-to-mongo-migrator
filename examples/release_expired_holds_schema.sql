CREATE TABLE holds (
    hold_id     NUMBER PRIMARY KEY,
    sku         VARCHAR2(20) NOT NULL,
    customer_id NUMBER NOT NULL,
    quantity    NUMBER(6) NOT NULL,
    status      VARCHAR2(10) NOT NULL,
    expires_at  DATE NOT NULL,
    deposit     NUMBER(10,2)
);

CREATE TABLE stock (
    sku       VARCHAR2(20) PRIMARY KEY,
    available NUMBER(8) NOT NULL,
    reserved  NUMBER(8) NOT NULL
);

CREATE TABLE refunds (
    refund_id   NUMBER PRIMARY KEY,
    hold_id     NUMBER NOT NULL,
    customer_id NUMBER NOT NULL,
    amount      NUMBER(10,2) NOT NULL,
    created_on  DATE NOT NULL
);

CREATE TABLE release_log (
    log_id   NUMBER PRIMARY KEY,
    run_on   DATE NOT NULL,
    released NUMBER,
    skipped  NUMBER,
    detail   VARCHAR2(200)
);

CREATE SEQUENCE refund_seq;
CREATE SEQUENCE release_log_seq;
