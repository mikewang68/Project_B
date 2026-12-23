CREATE TABLE trust_outbox (
 id VARCHAR(120) PRIMARY KEY, scope_key VARCHAR(240) NOT NULL, payload TEXT NOT NULL,
 state VARCHAR(20) NOT NULL DEFAULT 'READY', attempts INTEGER NOT NULL DEFAULT 0,
 next_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
 lease_token VARCHAR(36), lease_until TIMESTAMP WITH TIME ZONE,
 trust_event_id VARCHAR(36), file_state VARCHAR(20), chain_state VARCHAR(20), tx_id VARCHAR(128),
 last_error VARCHAR(1000), created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX trust_outbox_due ON trust_outbox(state,next_at);


CREATE OR REPLACE FUNCTION trust_outbox_preserve_snapshot() RETURNS trigger AS $$
BEGIN
 IF TG_OP = 'DELETE' THEN RAISE EXCEPTION 'TRUST outbox history cannot be deleted'; END IF;
 IF NEW.id IS DISTINCT FROM OLD.id OR NEW.scope_key IS DISTINCT FROM OLD.scope_key
    OR NEW.payload IS DISTINCT FROM OLD.payload OR NEW.created_at IS DISTINCT FROM OLD.created_at THEN
   RAISE EXCEPTION 'TRUST outbox business snapshot is immutable';
 END IF;
 RETURN NEW;
END;
$$ LANGUAGE plpgsql;
CREATE TRIGGER trust_outbox_preserve BEFORE UPDATE OR DELETE ON trust_outbox
 FOR EACH ROW EXECUTE PROCEDURE trust_outbox_preserve_snapshot();
