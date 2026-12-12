# Changelog

## 1.1.0 — 2026-12-12

### Added
- Custom aliases (`customAlias`) with conflict detection (`409`) and reserved route names.
- Optional link expiry (`expiresAt`); expired links return `410 Gone` and are not counted.

### Fixed
- **#42** Creating a link could silently overwrite an existing link whose code collided. Root cause: upsert
  (`MERGE`) on insert plus a short, non-cryptographic code generator. Inserts are now insert-only with collision
  retry (max 5 attempts) and codes come from `SecureRandom`. Regression tests added.

### Changed
- Database: nullable `links.expires_at` column added (`ALTER TABLE ... ADD COLUMN IF NOT EXISTS`); backward compatible.

## 1.0.0 — 2026-12-12

### Added
- Create, resolve (307 redirect), inspect and delete short links.
- Click analytics: total clicks, clicks by day, top referrers.
- URL safety validation (scheme allowlist, private/loopback host blocking, self-link prevention).
- Per-client rate limiting on link creation; request-id propagation; liveness and readiness endpoints.
