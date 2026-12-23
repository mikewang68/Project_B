BEGIN;

CREATE TABLE public.wms_device_inbox_conflict (
    event_id VARCHAR(255) NOT NULL REFERENCES public.wms_device_inbox(event_id),
    payload_sha256 CHAR(64) NOT NULL,
    wire_sha256 CHAR(64) NOT NULL,
    payload TEXT NOT NULL,
    recorded_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (event_id, payload_sha256)
);

DO $$
DECLARE role_name TEXT;
BEGIN
    FOR role_name IN SELECT rolname FROM pg_roles WHERE rolname IN ('wms_app','wms_zxj') LOOP
        EXECUTE 'REVOKE UPDATE, DELETE ON public.wms_device_inbox_conflict FROM ' || quote_ident(role_name);
        EXECUTE 'GRANT SELECT, INSERT ON public.wms_device_inbox_conflict TO ' || quote_ident(role_name);
    END LOOP;
END $$;

COMMIT;
