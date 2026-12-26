# Architecture

```mermaid
flowchart LR
  C[Clients] -->|REST| API[Spring Boot]
  P[Payment provider] -->|signed webhook| API
  API --> PG[(Postgres: truth)]
  API -->|GEO, last seen, queue| R[(Redis)]
  W[Dispatch and expiry jobs] --> R
  W --> PG
  API -->|SSE| C
  API -->|tool calls| L[LLM]
```

## Data model
- users(id, role, capacity, load, lat, lng)
- orders(id, customer_id, restaurant_id, rider_id, status, total, paid, idem_key, request_hash, ...)
- offers(id, order_id, rider_id, status, expires_at)
- payment_events(id, order_id)
- order_events(seq, order_id, status, at), filled by a trigger
- Redis: riders:geo, riders:seen, dispatch:queue

## No double assignment
The order row is locked while offering and accepting. A partial unique index allows one live
offer per order. A rider slot is reserved with one conditional update (`load < capacity`).

## Late accept
Accept requires `status = 'PENDING' AND expires_at > clock_timestamp()`, so it returns 409
OFFER_EXPIRED even before the expiry job has run.

## Location writes
Pings touch only Redis. Riders silent for 60 s are filtered from search and swept out.
To scale: shard the geo keys by city zone.

## Trade-offs
- A Redis list is simple but can lose a popped message; a database sweep re-queues waiting orders.
- One deployable. Tracking polls the database once a second per subscriber, which would need
  pub/sub at larger scale. Subscribers are held in memory, so one instance only.
- The assigned order comes from the JWT, never from the model. Answers fall back to a template
  if the model fails or claims a step the order never reached.
