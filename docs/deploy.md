# Deploying the demo for free (no card, no spending)

The demo is ONE container (API + dashboard) plus a Postgres and a Redis. There is no Kafka and no real bank
(`SPRING_PROFILES_ACTIVE=demo`, see [ADR 007](adr/007-in-process-event-transport.md)). It uses the pretend bank, so
every card number is a test card and no real money can ever move.

## Try it on your laptop first (needs Docker)
```
docker compose -f compose.demo.yaml up --build
```
Open http://localhost:8080, sign up, create an API key, make payments. Stop with `docker compose -f compose.demo.yaml down -v`.

## Option A: Render (Blueprint, one click)
You do this part; I cannot sign in for you.
1. Go to https://render.com and sign in with GitHub.
2. **New > Blueprint**, pick the `payflow` repository. Render reads `render.yaml` and proposes: web service `payforge`,
   Postgres `payforge-db`, Key Value `payforge-cache`, all on the **Free** plan.
3. If Render asks for a card at this step, **stop** and use Option B instead (nothing should cost money).
4. Click **Apply**. The first build takes about 8 to 10 minutes (it compiles the dashboard and the application).
5. Open the URL Render shows (`https://payforge-xxxx.onrender.com`).

Free-plan facts: the web service sleeps after 15 minutes idle and wakes in about a minute; the free Postgres is deleted
after 30 days unless upgraded (this is a demo: sign up again). The free Postgres is version 16, which is why migration
013 adds a `uuidv7()` look-alike (tested on Postgres 16 by `OlderPostgresMigrationTests`).

## Option B: no-card pieces you assemble yourself
- Database: **Neon** (https://neon.tech): create a project, copy host, database, user, password. `DB_PARAMS=?sslmode=require`.
- Redis: **Upstash** (https://upstash.com): create a database, copy the `rediss://` URL into `REDIS_URL`.
- The container: any host that runs a Docker image from a GitHub repo, for example a **Hugging Face Space** with the
  Docker SDK (set `app_port: 8080` in the Space's README header and add the variables below as Secrets).

Environment variables the container needs (profile `demo`):

| Variable | Value |
|---|---|
| `SPRING_PROFILES_ACTIVE` | `demo` |
| `DB_HOST`, `DB_PORT` (5432), `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`, `DB_PARAMS` | from the database |
| `REDIS_URL` | `redis://...` or `rediss://...` |
| `JWT_SECRET` | `openssl rand -base64 32` |
| `WEBHOOK_SECRET_KEY` | `openssl rand -base64 32` (must decode to exactly 32 bytes) |
| `IDEMPOTENCY_HASH_SECRET` | any long random string |

## What to know when it is running
- Webhooks to `localhost` or private addresses are refused (SSRF protection). Use a public receiver such as https://webhook.site.
- The "Bank connection" card on the Payments page lets you make the pretend bank slow, down, or lose answers.
- `GET /actuator/health` is the health check; `/swagger-ui` shows the API.
