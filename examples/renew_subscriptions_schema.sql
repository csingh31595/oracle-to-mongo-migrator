CREATE TABLE plans (
    plan_code     VARCHAR2(10) PRIMARY KEY,
    term_months   NUMBER(3) NOT NULL,
    monthly_price NUMBER(9,2) NOT NULL
);

CREATE TABLE subscriptions (
    sub_id        NUMBER PRIMARY KEY,
    account_id    NUMBER NOT NULL,
    plan_code     VARCHAR2(10) NOT NULL,
    status        VARCHAR2(12) NOT NULL,
    start_date    DATE NOT NULL,
    end_date      DATE NOT NULL,
    discount_type VARCHAR2(10),
    auto_renew    CHAR(1)
);

CREATE TABLE accounts (
    account_id  NUMBER PRIMARY KEY,
    credit      NUMBER(12,2),
    referred_by NUMBER
);

CREATE TABLE invoices (
    invoice_id NUMBER PRIMARY KEY,
    sub_id     NUMBER NOT NULL,
    account_id NUMBER NOT NULL,
    amount     NUMBER(12,2) NOT NULL,
    due_date   DATE NOT NULL,
    created_at TIMESTAMP NOT NULL
);

CREATE TABLE job_runs (
    run_id   NUMBER PRIMARY KEY,
    run_date DATE NOT NULL,
    renewed  NUMBER,
    failed   NUMBER,
    note     VARCHAR2(400)
);

CREATE SEQUENCE invoice_seq;
CREATE SEQUENCE job_run_seq;
