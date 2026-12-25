-- Платёж за ноябрь для объекта, которого нет в датасете.
INSERT INTO fact_payments_dist (realty_id, user_id, price, invoice_deadline, created_at)
SETTINGS insert_distributed_sync = 1, insert_quorum = 2
VALUES (999999, 999999, 12345, '2023-12-10', '2023-12-09 12:00:00');
