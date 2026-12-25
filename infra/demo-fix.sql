-- Удаляем только демонстрационный платёж. История карантина сохраняется.
ALTER TABLE fact_payments ON CLUSTER energosbyt
DELETE WHERE realty_id = 999999 AND user_id = 999999 AND price = 12345
 AND invoice_deadline = '2023-12-10' AND created_at = '2023-12-09 12:00:00'
SETTINGS mutations_sync = 2;
