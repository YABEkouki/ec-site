-- Feature154-D3a: every new order states its acceptance mode.
--
-- Production creates orders only as AUTHORIZED_ACCEPTANCE (checkout, Order.awaitingAcceptance). The V81 default
-- 'LEGACY' let an insert that forgot the column become a pre-Feature127 order whose deadline is taken as given.
-- Without the default such an insert fails on NOT NULL instead.
--
-- LEGACY stays allowed by ck_orders_acceptance_mode for now: tests still build orders with arbitrary deadlines in
-- that shape. Feature154-D3b moves them to the accepted shape and then refuses LEGACY.
ALTER TABLE orders ALTER COLUMN acceptance_mode DROP DEFAULT;
