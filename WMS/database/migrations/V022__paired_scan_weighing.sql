BEGIN;

ALTER TABLE public.wms_device_receipt
    ADD COLUMN scale_event_id VARCHAR(255) REFERENCES public.wms_device_inbox(event_id),
    ADD CONSTRAINT uq_wms_device_receipt_scale UNIQUE (scale_event_id);

CREATE INDEX idx_wms_device_inbox_recent_scan
    ON public.wms_device_inbox(device_id, observed_ms DESC)
    WHERE label IS NOT NULL;

COMMIT;
