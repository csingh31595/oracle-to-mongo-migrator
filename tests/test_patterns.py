import pytest

from migrator.patterns import scan, detect_multi_table_write
from migrator.schema import Category, Severity, Source


def categories(flags):
    return {f.category for f in flags}


def test_sequence_nextval_detected():
    flags = scan("INSERT INTO orders (id) VALUES (order_seq.NEXTVAL)")
    assert Category.SEQUENCE_IDENTITY in categories(flags)
    assert flags[0].severity == Severity.REQUIRES_DECISION
    assert flags[0].source == Source.PATTERN_REGISTRY


def test_autonomous_transaction_detected():
    flags = scan("PRAGMA AUTONOMOUS_TRANSACTION;")
    assert Category.AUTONOMOUS_TRANSACTION in categories(flags)


def test_trigger_pseudorecord_detected():
    flags = scan("IF :NEW.status != :OLD.status THEN audit_log(:NEW.id); END IF;")
    assert Category.TRIGGER_BODY in categories(flags)


def test_rowid_detected():
    flags = scan("SELECT ROWID FROM orders WHERE status = 'PENDING'")
    assert Category.ROWID_USAGE in categories(flags)


def test_bulk_collect_detected():
    flags = scan("SELECT * BULK COLLECT INTO v_orders FROM orders;")
    assert Category.BULK_OPERATION in categories(flags)


def test_forall_detected():
    flags = scan("FORALL i IN 1..v_orders.COUNT UPDATE orders SET status = 'DONE'")
    assert Category.BULK_OPERATION in categories(flags)


def test_merge_statement_detected():
    flags = scan("MERGE INTO orders o USING staging s ON (o.id = s.id) WHEN MATCHED THEN UPDATE SET o.status = s.status")
    assert Category.MERGE_UPSERT in categories(flags)


def test_trunc_sysdate_detected():
    flags = scan("WHERE created_date >= TRUNC(SYSDATE) - 7")
    assert Category.DATE_TRUNCATION in categories(flags)


def test_clean_statement_produces_no_flags():
    flags = scan("SELECT order_id, status FROM orders WHERE customer_id = :1")
    assert flags == []


def test_multiple_rules_can_fire_on_same_source():
    source = """
    DECLARE
      v_id NUMBER;
    BEGIN
      v_id := order_seq.NEXTVAL;
      INSERT INTO orders (id, created_date) VALUES (v_id, TRUNC(SYSDATE));
    END;
    """
    flags = scan(source)
    cats = categories(flags)
    assert Category.SEQUENCE_IDENTITY in cats
    assert Category.DATE_TRUNCATION in cats


def test_single_table_write_not_flagged():
    flags = detect_multi_table_write("INSERT INTO orders (id) VALUES (1)")
    assert flags == []


def test_multi_table_write_detected():
    source = """
    INSERT INTO orders (id) VALUES (1);
    UPDATE inventory SET qty = qty - 1 WHERE sku = 'ABC';
    DELETE FROM reservations WHERE order_id = 1;
    """
    flags = detect_multi_table_write(source)
    assert len(flags) == 1
    assert flags[0].category == Category.MULTI_TABLE_TRANSACTION
    assert flags[0].severity == Severity.REQUIRES_DECISION
    assert "ORDERS" in flags[0].source_snippet
    assert "INVENTORY" in flags[0].source_snippet
    assert "RESERVATIONS" in flags[0].source_snippet


def test_same_table_written_twice_not_flagged_as_multi_table():
    source = """
    INSERT INTO orders (id) VALUES (1);
    UPDATE orders SET status = 'CONFIRMED' WHERE id = 1;
    """
    flags = detect_multi_table_write(source)
    assert flags == []


def test_trigger_timing_clause_not_mistaken_for_update_statement():
    # Regression test for a real bug: "AFTER UPDATE OF status ON orders" is
    # trigger-definition syntax, not a DML statement — a naive
    # UPDATE\s+(\w+) regex captured "OF" as a bogus table name here,
    # inflating the distinct-table count and causing a false
    # multi_table_transaction flag. Caught by eval/run_eval.py reporting
    # registry accuracy below 100% against the real labeled job files, not
    # by this unit test — added here afterward to lock in the fix.
    source = """
    CREATE OR REPLACE TRIGGER orders_audit_trg
    AFTER UPDATE OF status ON orders
    FOR EACH ROW
    BEGIN
      INSERT INTO order_status_audit (order_id) VALUES (:NEW.order_id);
    END;
    """
    flags = detect_multi_table_write(source)
    assert flags == []


def test_merge_update_set_clause_not_mistaken_for_second_table():
    # Regression test for the same class of bug: MERGE's
    # "WHEN MATCHED THEN UPDATE SET col = val" has no table name between
    # UPDATE and SET (it's implicit on the merge target) — the naive
    # regex captured "SET" itself as a bogus second table.
    source = """
    MERGE INTO inventory i
    USING staging s ON (i.sku = s.sku)
    WHEN MATCHED THEN UPDATE SET i.qty_on_hand = s.qty_on_hand
    WHEN NOT MATCHED THEN INSERT (sku, qty_on_hand) VALUES (s.sku, s.qty_on_hand);
    """
    flags = detect_multi_table_write(source)
    assert flags == []


@pytest.mark.parametrize("declaration", ["NUMBER(12,4)", "number (10, 2)", "NUMBER(*,2)", "NUMBER(5,-2)"])
def test_fixed_scale_number_detected(declaration):
    flags = scan(f"l_amount {declaration};")
    assert [f.category for f in flags] == [Category.NUMBER_PRECISION]


@pytest.mark.parametrize("declaration", ["NUMBER", "NUMBER(10)", "NUMBER(10,0)", "PHONE_NUMBER(1,2)"])
def test_integer_or_unscaled_number_not_flagged(declaration):
    assert scan(f"l_count {declaration};") == []


@pytest.mark.parametrize(
    "source,category",
    [
        ("SAVEPOINT before_row;", Category.SAVEPOINT),
        ("SELECT id FROM t FOR UPDATE SKIP LOCKED;", Category.ROW_LOCKING),
        ("x := fee_pkg.calculate_fee(id);", Category.EXTERNAL_CALL),
        ("WHERE id NOT IN (SELECT ref FROM t)", Category.NOT_IN_SUBQUERY),
        ("SELECT DECODE(a, NULL, 1, 2) FROM t", Category.DECODE_NULL),
        ("d := ADD_MONTHS(d, 1);", Category.MONTH_ARITHMETIC),
    ],
)
def test_behavior_gap_detected(source, category):
    assert [f.category for f in scan(source)] == [category]


@pytest.mark.parametrize(
    "source",
    [
        "ROLLBACK TO before_row;",
        "AFTER UPDATE OF status ON orders",
        "WHERE status NOT IN ('A', 'B')",
        "INSERT INTO app.orders (id) VALUES (1);",
        "l_rows.DELETE(1); l_rows.EXTEND(2);",
        "WHERE a.id = b.id(+)",
        "DBMS_OUTPUT.PUT_LINE('x');",
        "v := l_orders(i).customer_id;",
    ],
)
def test_lookalikes_not_flagged(source):
    assert scan(source) == []


@pytest.mark.parametrize(
    "source",
    [
        "UPDATE orders o SET o.a = 1; UPDATE stock s SET s.b = 2;",
        "UPDATE app.orders SET a = 1; UPDATE app.stock SET b = 2;",
        'UPDATE "APP"."ORDERS" o SET a = 1; INSERT INTO "APP"."STOCK" VALUES (1);',
        "INSERT INTO app.orders VALUES (1); INSERT INTO app.stock VALUES (2);",
        "DELETE holds WHERE id = 1; UPDATE stock SET b = 2;",
        "DELETE app.holds h WHERE h.id = 1; DELETE stock;",
        "INSERT INTO hr.orders VALUES (1); INSERT INTO archive.orders VALUES (1);",
    ],
)
def test_multi_table_write_detected_in_common_spellings(source):
    assert len(detect_multi_table_write(source)) == 1


@pytest.mark.parametrize(
    "source",
    [
        "UPDATE app.orders o SET a = 1; DELETE FROM orders; DELETE orders WHERE a = 1;",
        "AFTER DELETE ON orders BEGIN UPDATE stock SET b = 2; END;",
        "BEFORE INSERT OR DELETE OR UPDATE ON orders BEGIN INSERT INTO log_t VALUES (1); END;",
        "REFERENCES parent ON DELETE CASCADE; UPDATE stock SET b = 2;",
        "v_ids.DELETE; SELECT a FROM t FOR UPDATE OF a; UPDATE stock SET b = 2;",
    ],
)
def test_single_table_write_not_reported_as_multi_table(source):
    assert detect_multi_table_write(source) == []


def test_many_long_table_names_fit_the_flag():
    source = "".join(f"INSERT INTO customer_order_history_{i} VALUES (1);" for i in range(12))
    assert len(detect_multi_table_write(source)) == 1


@pytest.mark.parametrize("gap", ["  ", "\n    "])
def test_schema_qualified_table_is_not_an_external_call(gap):
    assert scan(f"INSERT INTO{gap}app.orders (id) VALUES (1);") == []
