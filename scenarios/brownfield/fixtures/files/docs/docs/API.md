# API reference

## Create a link

```http
POST /api/v1/links
Content-Type: application/json

{"url": "https://example.com/docs"}
```

```http
HTTP/1.1 201 Created
Location: /api/v1/links/Xk3P9aQ

{"code":"Xk3P9aQ","shortUrl":"http://localhost:8080/Xk3P9aQ","targetUrl":"https://example.com/docs","createdAt":"2026-12-12T21:00:00Z"}
```

### With a custom alias and expiry

```http
POST /api/v1/links
Content-Type: application/json

{"url": "https://example.com/sale", "customAlias": "flash-sale", "expiresAt": "2026-12-31T23:59:59Z"}
```

`201` with `"code":"flash-sale"` and `"expiresAt":"2026-12-31T23:59:59Z"`. `409 Conflict` if `flash-sale` is taken;
`400` if the alias is malformed or reserved, or `expiresAt` is in the past or more than 5 years ahead.

Errors: `400` invalid or unsafe URL, `429` rate limited (`Retry-After` header), `503` code allocation failed (retry).

## Follow a link

```http
GET /Xk3P9aQ
```

```http
HTTP/1.1 307 Temporary Redirect
Location: https://example.com/docs
Cache-Control: no-store
```

`404` if the code does not exist, `410 Gone` if the link has expired.

## Stats

```http
GET /api/v1/links/Xk3P9aQ/stats
```

```json
{"code":"Xk3P9aQ","totalClicks":2,"clicksByDay":{"2026-12-12":2},"topReferrers":[{"referrer":"https://news.example","clicks":1}]}
```

## Delete

`DELETE /api/v1/links/{code}` → `204`, or `404` if unknown.

## Error format

```json
{"type":"about:blank","title":"Invalid URL","status":400,"detail":"only http and https URLs are allowed","instance":"/api/v1/links"}
```
