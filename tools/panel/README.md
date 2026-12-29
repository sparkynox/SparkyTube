# SparkyTube Panel v2

Drop-in upgrade for `bot-hosting.cloud` (256 MB RAM / Flask + Python stdlib only — **no extra packages needed**).

## Upgrading your existing panel
1. **Keep** your existing `secret.json` and `panel.db` (do **not** delete them).
2. Replace `panel.py` (and optionally `requirements.txt`, which is still just `flask`).
3. Click **Restart** in the panel.
   - New SQLite tables (`meta`, `plugins`) are created automatically without touching `users`, `reports`, or `shots`.
   - Your existing admin URL and password stay the same.

## Public APIs
- `POST /api/usage` — unchanged, plus optional `clientHealth` map per InnerTube client.
- `POST /api/report` — unchanged (feedback + crash reports + up to 3 images).
- `GET /api/status` — live announcement / maintenance banner JSON.
- `GET /api/clients` — auto-refreshed YouTube `INNERTUBE_CLIENT_VERSION` + manual overrides + optional SHA-256-verified EJS override.
- `GET /api/plugins` — enabled plugins catalog for the app's Plugin Store.
- `GET /api/proxy/ryd?videoId=...` — TTL-cached Return YouTube Dislike proxy (30m).
- `GET /api/proxy/sb?videoID=...&categories=...` — TTL-cached SponsorBlock proxy (15m).
- `GET /api/proxy/dearrow?videoID=...` — TTL-cached DeArrow branding proxy (30m).
- `GET /health` — simple health check + cache size.

## Security & RAM
- Bounded LRU cache: max 300 items × 64 KB (strictly < 4 MB worst-case).
- Strict `videoId` regex + per-IP rate limiting on all proxy routes (cannot be abused as an open proxy).
- HTTPS-only URLs and 64-hex SHA-256 validation for plugin entries and EJS solver overrides.
- Admin session cookies stay `HttpOnly`, `SameSite=Strict`, `Secure`, with CSRF protection.
