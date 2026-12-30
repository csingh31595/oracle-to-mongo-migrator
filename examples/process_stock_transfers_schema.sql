CREATE TABLE stock (
  warehouse_id NUMBER(10)    NOT NULL,
  sku          VARCHAR2(20)  NOT NULL,
  on_hand      NUMBER(10)    NOT NULL,
  updated_on   DATE,
  CONSTRAINT stock_pk PRIMARY KEY (warehouse_id, sku),
  CONSTRAINT stock_not_negative CHECK (on_hand >= 0)
);

CREATE TABLE transfer_requests (
  request_id     NUMBER(10)   PRIMARY KEY,
  from_warehouse NUMBER(10)   NOT NULL,
  to_warehouse   NUMBER(10)   NOT NULL,
  sku            VARCHAR2(20) NOT NULL,
  qty            NUMBER(10),
  unit_cost      NUMBER(10,2),
  requested_on   DATE         NOT NULL,
  status         VARCHAR2(10) NOT NULL,
  processed_on   DATE
);

CREATE TABLE reservations (
  reservation_id NUMBER(10) PRIMARY KEY,
  request_id     NUMBER(10) NOT NULL
);

CREATE TABLE stock_ledger (
  ledger_id    NUMBER(10)   PRIMARY KEY,
  request_id   NUMBER(10)   NOT NULL,
  warehouse_id NUMBER(10)   NOT NULL,
  sku          VARCHAR2(20) NOT NULL,
  qty_change   NUMBER(10)   NOT NULL,
  value_change NUMBER(12,2) NOT NULL,
  created_on   DATE         NOT NULL
);

CREATE TABLE transfer_runs (
  run_id      NUMBER(10)   PRIMARY KEY,
  run_date    DATE         NOT NULL,
  moved       NUMBER(10)   NOT NULL,
  rejected    NUMBER(10)   NOT NULL,
  total_value NUMBER(12,2) NOT NULL
);

CREATE TABLE transfer_errors (
  error_id   NUMBER(10)    PRIMARY KEY,
  request_id NUMBER(10),
  message    VARCHAR2(200),
  logged_on  DATE          NOT NULL
);

CREATE SEQUENCE ledger_seq;
CREATE SEQUENCE run_seq;
CREATE SEQUENCE error_seq;
