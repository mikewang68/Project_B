BEGIN;

CREATE TABLE public.wms_psms_arrangement (
    task_id BIGINT PRIMARY KEY REFERENCES public.wms_psms_task(id),
    leader_id BIGINT NOT NULL REFERENCES public.auth_user(id),
    note VARCHAR(256),
    arranged_by BIGINT NOT NULL REFERENCES public.auth_user(id),
    arranged_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE public.wms_psms_arrangement_member (
    task_id BIGINT NOT NULL REFERENCES public.wms_psms_arrangement(task_id),
    user_id BIGINT NOT NULL REFERENCES public.auth_user(id),
    PRIMARY KEY (task_id, user_id)
);

DO $$
DECLARE
    role_name TEXT;
BEGIN
    FOR role_name IN SELECT rolname FROM pg_roles WHERE rolname IN ('wms_app','wms_zxj') LOOP
        EXECUTE 'GRANT SELECT, INSERT ON public.wms_psms_arrangement, public.wms_psms_arrangement_member TO '
            || quote_ident(role_name);
    END LOOP;
END $$;

COMMIT;
