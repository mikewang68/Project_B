BEGIN;

ALTER TABLE public.stockout_serial_pick ADD COLUMN shipped_at TIMESTAMP WITH TIME ZONE;

CREATE INDEX idx_inv_balance_scope_batch
    ON public.inv_balance(company_id, warehouse_id, owner_id, batch_code);

COMMIT;
