CREATE TABLE users (
  id UUID PRIMARY KEY,
  role TEXT NOT NULL CHECK (role IN ('CUSTOMER','RESTAURANT','RIDER','ADMIN')),
  capacity INT NOT NULL DEFAULT 0,
  load INT NOT NULL DEFAULT 0 CHECK (load >= 0 AND load <= capacity),
  lat DOUBLE PRECISION,
  lng DOUBLE PRECISION
);
CREATE TABLE orders (
  id UUID PRIMARY KEY,
  customer_id UUID NOT NULL REFERENCES users(id),
  restaurant_id UUID NOT NULL REFERENCES users(id),
  rider_id UUID REFERENCES users(id),
  status TEXT NOT NULL,
  total BIGINT NOT NULL,
  paid BOOLEAN NOT NULL DEFAULT FALSE,
  items TEXT NOT NULL,
  drop_lat DOUBLE PRECISION NOT NULL,
  drop_lng DOUBLE PRECISION NOT NULL,
  idem_key TEXT NOT NULL,
  request_hash TEXT NOT NULL,
  created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
  UNIQUE (customer_id, idem_key)
);
