BEGIN;

CREATE TABLE public.stock_weighing (
    source_code VARCHAR(64) NOT NULL,
    ticket_no VARCHAR(80) NOT NULL,
    company_id BIGINT NOT NULL REFERENCES public.auth_company(id),
    warehouse_id BIGINT NOT NULL REFERENCES public.wms_warehouse(id),
    owner_id BIGINT NOT NULL REFERENCES public.wms_owner(id),
    direction VARCHAR(8) NOT NULL CHECK (direction IN ('INBOUND', 'OUTBOUND')),
    order_id BIGINT NOT NULL,
    line_id BIGINT NOT NULL,
    location_code VARCHAR(64) NOT NULL,
    vehicle_ref VARCHAR(64) NOT NULL,
    measured_at TIMESTAMP WITH TIME ZONE NOT NULL,
    gross_kg INTEGER NOT NULL,
    tare_kg INTEGER NOT NULL CHECK (tare_kg > 0 AND gross_kg > tare_kg),
    operation_id BIGINT NOT NULL UNIQUE REFERENCES public.inv_operation(id),
    confirmed_by BIGINT NOT NULL REFERENCES public.auth_user(id),
    confirmed_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (source_code, ticket_no)
);

CREATE INDEX idx_stock_weighing_order
    ON public.stock_weighing(company_id, warehouse_id, owner_id, direction, order_id, confirmed_at);

DO $$
DECLARE role_name TEXT;
BEGIN
    FOR role_name IN SELECT rolname FROM pg_roles WHERE rolname IN ('wms_app','wms_zxj') LOOP
        EXECUTE 'REVOKE UPDATE, DELETE ON public.stock_weighing FROM ' || quote_ident(role_name);
        EXECUTE 'GRANT SELECT, INSERT ON public.stock_weighing TO ' || quote_ident(role_name);
    END LOOP;
END $$;

COMMIT;
