CREATE TABLE offers (
  id UUID PRIMARY KEY,
  order_id UUID NOT NULL REFERENCES orders(id),
  rider_id UUID NOT NULL REFERENCES users(id),
  status TEXT NOT NULL CHECK (status IN ('PENDING','ACCEPTED','EXPIRED','CLOSED')),
  expires_at TIMESTAMPTZ NOT NULL
);
-- The database itself refuses a second live offer for the same order.
CREATE UNIQUE INDEX one_live_offer_per_order ON offers(order_id) WHERE status IN ('PENDING','ACCEPTED');
CREATE INDEX offers_pending ON offers(expires_at) WHERE status = 'PENDING';
CREATE INDEX offers_rider ON offers(rider_id, status);
CREATE INDEX orders_waiting ON orders(id) WHERE status = 'READY' AND rider_id IS NULL;
