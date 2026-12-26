# Tomato Live

## Run locally
    docker compose up -d
    export JWT_SECRET="$(openssl rand -hex 32)" EVAL_ENABLED=true
    mvn spring-boot:run
API docs: http://localhost:8080/docs

## Status
Done (not yet tested): JWT roles, eval actors, order create/read/status.
Pending: payments, locations, dispatch, tracking, AI support, tests.

## AI usage log
- 26 Dec: Claude planned the stack and generated the initial auth and order code.
