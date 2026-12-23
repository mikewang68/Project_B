BEGIN;

CREATE TABLE public.wms_device_inbox (
    event_id VARCHAR(255) PRIMARY KEY,
    device_id VARCHAR(63) NOT NULL,
    wire_sha256 CHAR(64) NOT NULL,
    payload_sha256 CHAR(64) NOT NULL,
    payload TEXT NOT NULL,
    observed_ms BIGINT NOT NULL,
    source_ms BIGINT,
    label VARCHAR(96),
    review_reason VARCHAR(160),
    received_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE public.wms_device_receipt (
    event_id VARCHAR(255) PRIMARY KEY REFERENCES public.wms_device_inbox(event_id),
    order_id BIGINT NOT NULL REFERENCES public.stockin_order(id),
    line_id BIGINT NOT NULL REFERENCES public.stockin_order_line(id),
    location_code VARCHAR(64) NOT NULL,
    operation_code VARCHAR(64) NOT NULL,
    confirmed_by BIGINT NOT NULL REFERENCES public.auth_user(id),
    confirmed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE public.wms_device_label_binding (
    device_id VARCHAR(63) NOT NULL,
    label VARCHAR(96) NOT NULL,
    good_id BIGINT NOT NULL REFERENCES public.wms_good(id),
    batch_code VARCHAR(64) NOT NULL CHECK (batch_code <> '' AND batch_code <> '-'),
    PRIMARY KEY (device_id, label)
);

DO $$
DECLARE role_name TEXT;
BEGIN
    FOR role_name IN SELECT rolname FROM pg_roles WHERE rolname IN ('wms_app','wms_zxj') LOOP
        EXECUTE 'REVOKE UPDATE, DELETE ON public.wms_device_inbox, public.wms_device_receipt FROM ' || quote_ident(role_name);
        EXECUTE 'GRANT SELECT, INSERT ON public.wms_device_inbox, public.wms_device_receipt TO ' || quote_ident(role_name);
        EXECUTE 'REVOKE INSERT, UPDATE, DELETE ON public.wms_device_label_binding FROM ' || quote_ident(role_name);
        EXECUTE 'GRANT SELECT ON public.wms_device_label_binding TO ' || quote_ident(role_name);
    END LOOP;
END $$;

COMMIT;
