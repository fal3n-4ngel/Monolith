# 🚀 Monolith Application Integration Guide

How to connect a new application to Monolith's server-to-server event ingest and its BigQuery
warehouse. Onboarding is **self-service from the Manage Apps UI (`/apps`)** — no Java edits,
no PR required, no manual BigQuery setup, and no new Secret Manager entry.

---

## Integration at a glance

```
[ 1. Register in /apps ] ──► [ 2. Assign Roles & Keys ] ──► [ 3. Wire Postback / Copy Agent Prompt ]
 app id + domains/events       per-app RBAC + optional         non-blocking POST from your backend
 + instant mono_k1_ key        envelope encryption key         (or paste the generated prompt to your agent)
 + sync BigQuery tables
```

---

## Step 1 — Register the app in `/apps` (or via Admin API)

Open **[Manage Apps](https://monolith.adithyakrishnan.com/apps)** (Admin role required) and submit:

- **App id** — lowercase, dashes only, e.g. `task-app`. Becomes the `sourceApp` value and the
  BigQuery table prefix (`task_app_*`).
- **Domains & Event names** — `UPPER_SNAKE_CASE`, unique across every app, e.g. `TASK_CREATED`,
  `TASK_COMPLETED`. Names ending `_CREATED/_ADDED/_LOGGED`, `_UPDATED/_CHANGED`,
  `_DELETED/_REMOVED` get their action inferred; anything else needs `:create|update|delete`.
- **Readback reports** *(optional)* — enable readback reports if the app needs to query its own
  BigQuery reports.

When saved (`POST /api/v1/admin/apps`), `monolith-api`:

| What | Where | Result |
| :--- | :--- | :--- |
| **App Allowlist** | `AppRegistry` + Firestore (`monolith_apps`) | Merges with the baseline `src/main/resources/apps.json` and takes effect immediately. |
| **BigQuery tables** | `BigQuerySchemaProvisioner.provisionSync()` | `task_app_<domain>` tables created synchronously (`CREATE TABLE IF NOT EXISTS`), partitioned by day, clustered on `(local_user_id, event_type)`. |
| **`all_events` view** | same | Rebuilt (`CREATE OR REPLACE VIEW`) to union the new tables immediately. |
| **API key** | `DynamicKeyStore` + Firestore (`monolith_keys`) | Issues a one-time `mono_k1_...` bearer token and stores only its SHA-256 hash in Firestore. |

> **Copy the `mono_k1_...` key immediately** from the banner in `/apps` and store it in your app's
> secret manager / `.env` as `MONOLITH_API_KEY`. You can rotate it anytime in `/apps` (requires typing the `app-id` to confirm).

---

## Step 2 — Assign user roles & optional payload encryption

In **`/apps`**:

1. **Assign Google users** to your app scope (`task-app` or `all`) with a role:
   - `viewer` — audit metadata only (`payload.encrypted` remains locked)
   - `elevated_viewer` — decrypts payloads, runs BigQuery reports, exports CSV
   - `admin` — full access to manage apps, keys, and roles
2. **Add payload encryption keys** *(optional)* via the app's **Lock** drawer if your app encrypts
   sensitive payloads before sending. Secrets are envelope-wrapped with `MONOLITH_MASTER_KEK` and
   stored in Firestore (`monolith_encryption`).

---

## Step 3 — Copy the AI Agent Prompt (or wire manually)

In `/apps` (the issued-key banner or the ✨ icon on any app row) or in `/docs` (**Step 4 · Copy-Paste AI Agent Prompt**), click **Copy Agent Prompt** and paste it into your AI coding agent to generate the non-blocking postback dispatcher automatically.

---

## Step 4 — Emit events from your app

Server-to-server, after the write has committed in your own database — never from a browser.

### Endpoint

- **URL:** `POST https://monolith-postbacks.adithyakrishnan.com/api/v1/events/postback`
- **Header:** `Authorization: Bearer <your key>`
- **Content-Type:** `application/json`

### Payload

```json
{
  "sourceApp": "task-app",
  "eventId": "a7b8c9d0-1234-5678-90ab-cdef12345678",
  "eventType": "TASK_COMPLETED",
  "userId": "usr_99182",
  "entityId": "task_4412",
  "itemCount": 1,
  "timestamp": 1787726400000,
  "payload": { "userEmail": "user@example.com", "environment": "production" }
}
```

### Reference dispatcher (TypeScript / Next.js)

```typescript
import { after } from "next/server";

export function recordDomainEvent(event: {
  eventType: string;
  userId: string;
  userEmail: string;
  entityId?: string;
  payload?: Record<string, unknown>;
}) {
  after(async () => {
    await fetch("https://monolith-postbacks.adithyakrishnan.com/api/v1/events/postback", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        Authorization: `Bearer ${process.env.MONOLITH_API_KEY}`,
      },
      body: JSON.stringify({
        sourceApp: "task-app",
        eventId: crypto.randomUUID(),
        eventType: event.eventType,
        userId: event.userId,
        entityId: event.entityId,
        itemCount: 1,
        timestamp: Date.now(),
        payload: {
          ...event.payload,
          userEmail: event.userEmail,
          environment: process.env.NODE_ENV || "production",
        },
      }),
    });
  });
}
```

**Practices:** fire-and-forget (never block a user response on telemetry); send `itemCount: 50`
for a bulk operation rather than 50 requests; keep payloads under 16 KB and free of PII or
free-text notes — amounts, categories, and IDs only.

---

## Step 5 — Read your events back

`GET https://monolith-postbacks.adithyakrishnan.com/api/v1/audit/logs`, same bearer key.

```bash
curl -s -G https://monolith-postbacks.adithyakrishnan.com/api/v1/audit/logs \
  -H "Authorization: Bearer $MONOLITH_API_KEY" \
  --data-urlencode 'userId=usr_99182' \
  --data-urlencode 'eventType=TASK_COMPLETED' \
  --data-urlencode 'limit=100'
```

Returns `{ scope, count, results[], nextBefore }`, newest first. Filters: `userId`,
`domain`, `eventType`, `from` / `before` (ISO-8601 or epoch millis), `limit` (default 50,
max 200). Paginate by passing the previous `nextBefore` as `before`. With no `from`, only the
last 30 days are scanned.

**Isolation.** `source_app` is fixed to your key's app; `?sourceApp=<other app>` is a `403`.
Cross-app reads need a dedicated cross-app credential.

---

## Fail-closed policy

- **Unregistered `sourceApp` or `eventType` → `400`** (`unknown_source_app` / `unknown_event_type`), nothing stored.
- **No / bad key → `401`.** Reads for another app → `403`.
- **`202 Accepted`** on ingest: validated and queued; the BigQuery write is off the request thread, not a durability guarantee.
- Per-IP and per-credential rate limits apply to ingest and to each read independently.

---

## Direct BigQuery queries (operator)

All `{app}_{domain}` tables in the `events` dataset share a 10-column schema (`event_id`,
`source_app`, `local_user_id`, `event_type`, `action`, `entity_id`, `item_count`, `occurred_at`,
`received_at`, `payload`), partitioned by `occurred_at` and clustered by `(local_user_id, event_type)`.
`events.all_events` unions every registered table:

```sql
SELECT
  domain,
  event_type,
  action,
  entity_id,
  item_count,
  occurred_at,
  payload
FROM `portfolio-api-505006.events.all_events`
WHERE local_user_id = 'YOUR_USER_ID'
ORDER BY occurred_at DESC;
```
