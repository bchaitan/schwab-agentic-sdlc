# Reliability

"More reliable" was clarified as: **redirects are the critical path and must stay available; analytics must not be
silently lost; readiness must tell the truth.**

## Failure modes and behavior

| Failure | Before | After |
|---|---|---|
| Click insert fails or is slow | Redirect fails (500) or waits | Redirect unaffected: click is buffered; flush retries with exponential backoff (max 30 s) |
| Database briefly unavailable | Every redirect fails | Recently resolved links redirect from an LRU cache; unknown links get `503 Retry-After: 5` |
| Sustained analytics outage | n/a | Buffer bounded at `queue-capacity`; overflow is **counted** (`dropped`) and logged, never silent |
| Deleted link during outage | n/a | Cache entry evicted on delete, so it cannot be resurrected |
| Database down | `/readyz` 503 | unchanged (`/readyz` 503), plus `analytics: DEGRADED` while flushes back off |

## Trade-offs

- **In-memory buffer**: events buffered at the moment a process crashes are lost. A durable queue (Kafka/SQS) or
  an outbox table would close this gap; out of scope for a single-node deployment. The loss window is bounded by
  `flush-interval-ms` under normal operation and is visible in `/api/v1/ops/reliability`.
- **Cache staleness**: a link's target cannot change after creation (only deletion), so the cache only needs
  eviction on delete; with multiple instances, a delete on one instance is not propagated (TTL or pub/sub needed).
- **503 vs 404** during an outage: we prefer an honest retryable error over a false "not found".

## Observability

`GET /api/v1/ops/reliability` → `{"analytics":{"pending":0,"capacity":10000,"recorded":1234,"dropped":0,"flushFailures":0,"degraded":false},"linkCacheEntries":42}`
