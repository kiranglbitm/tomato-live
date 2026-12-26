CREATE TABLE payment_events (
  id TEXT PRIMARY KEY,
  order_id UUID NOT NULL REFERENCES orders(id),
  received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
