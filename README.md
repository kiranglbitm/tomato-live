# Tomato Live: order dispatch and live tracking backend

Live API docs: https://tomato-live-production-2e59acc1.up.railway.app/docs

Java 21, Spring Boot, Postgres, Redis (GEO and a list queue), SSE.

## Run locally
Start Docker, then:

    docker compose up -d          # Postgres on 5433, Redis on 6379
    set the variables from .env.example in your shell
    mvn spring-boot:run

## Test logins
There is no password sign-up for test users. With `EVAL_ENABLED=true`, `POST /api/eval/actors`
returns ids and JWTs for riders, restaurants and customers.
Admin: `POST /api/auth/admin-login` with `{"password": ADMIN_PASSWORD}`.

## API
| Endpoint | Who |
|---|---|
| POST /api/orders (Idempotency-Key) | customer |
| GET /api/orders/:id | owner, restaurant, assigned rider, admin |
| POST /api/orders/:id/status `{"status":"READY"}` | per state machine |
| POST /api/riders/:id/location `{"lat","lng"}` | that rider |
| GET /api/riders/:id/offers, POST .../offers/:offerId/accept | that rider |
| POST /api/payments/webhook | signed |
| GET /api/orders/:id/track (SSE: `status` and `update` events, Bearer header) | owner and participants |
| POST /api/support/ask `{"question","orderId"?}` | customer, admin |
| GET /api/ops/delays | admin |

Order body: `{"restaurantId", "items":[{"name","qty","price"}], "drop":{"lat","lng"}}`

## Cancellation rules
PLACED: customer, restaurant or admin. ACCEPTED: restaurant or admin. READY: admin. Later: not allowed.

## Simulator (100 moving riders, 200 orders)
    java simulator/Simulator.java http://localhost:8080

## Status
Done: M1 to M7, G2.
Not done: G1 (no JUnit integration tests yet), batching logic, surge, rate limiting.
Known limits: item prices come from the client (no menu); ETA uses assumed speed and prep time.

## AI usage log
- 26-27 Dec: Claude (AI assistant) chose the stack with me and wrote the application code,
  the simulator, the test scripts and these documents. I set up the environment, ran and tested
  the flows, and deployed to Railway.
