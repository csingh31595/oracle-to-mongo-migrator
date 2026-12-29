CREATE OR REPLACE PROCEDURE purge_expired_sessions AS
BEGIN
    FOR s IN (SELECT session_id FROM sessions WHERE expires_at < SYSDATE) LOOP
        BEGIN
            DELETE FROM sessions WHERE session_id = s.session_id;
            COMMIT;
        EXCEPTION
            WHEN OTHERS THEN NULL;
        END;
    END LOOP;
END purge_expired_sessions;
/
