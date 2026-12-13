# Sol Next — 5-Minute Global Brand Domain, Cloudflare R2 & Email OTP Runbook

This runbook upgrades Sol Next to a custom brand domain (`api.YOUR_DOMAIN` + `dl.YOUR_DOMAIN`), global zero-egress Cloudflare R2 OTA distribution, international Email OTP sign-in (Resend), and privacy-safe global country analytics — with **100% zero downtime and zero impact** on existing `v0.3.1` through `v0.3.3` users connected to `webui.67-230-181-51.sslip.io`.

> **Zero-Breakage Rule:** Keep the existing `webui.67-230-181-51.sslip.io` Nginx vhost and TLS cert permanently intact. Existing Android apps continue working with zero forced logouts while new builds transition smoothly to `api.YOUR_DOMAIN` and `dl.YOUR_DOMAIN`.

---

## Step 1 — DNS & Edge Geo Header (1 minute)

In Cloudflare DNS for `YOUR_DOMAIN`:

1. Add an `A` record for **`api.YOUR_DOMAIN`** pointing to your VPS IP (`67.230.181.51`), with **Proxy status = Proxied (Orange Cloud)**.
2. In Cloudflare Dashboard → **Rules → Settings / Managed Transforms**, confirm **Add visitor location headers** (or standard `CF-IPCountry` header) is enabled. Cloudflare automatically sends a 2-letter ISO country code in `CF-IPCountry` to your origin (never storing visitor IPs in Sol Next).
3. In Cloudflare **SSL/TLS → Origin Server**, generate a 15-year Origin Certificate for `*.YOUR_DOMAIN, YOUR_DOMAIN` and save it on the VPS at:
   - `/etc/ssl/sol-next/fullchain.pem`
   - `/etc/ssl/sol-next/privkey.pem` (`chmod 600`)
   Set Cloudflare SSL/TLS mode to **Full (strict)**.

---

## Step 2 — Cloudflare R2 Bucket & Release Sync (1 minute)

1. In Cloudflare Dashboard → **R2 Object Storage**, create a bucket named `sol-next-releases`.
2. Open bucket **Settings → Public access → Custom Domains** and connect **`dl.YOUR_DOMAIN`** (Cloudflare provisions DNS + edge TLS automatically with zero egress fees).
3. Create an R2 API Token (**Object Read & Write** scoped to `sol-next-releases`) and note `CF_ACCOUNT_ID`, `AWS_ACCESS_KEY_ID`, and `AWS_SECRET_ACCESS_KEY`.
4. Sync `v0.3.6` APKs, `sol-bridge-*` desktop binaries, `SHA256SUMS.txt`, and `latest.json` with SHA-256 verification:

```bash
export R2_BUCKET="sol-next-releases"
export CF_ACCOUNT_ID="<your-cloudflare-account-id>"
export AWS_ACCESS_KEY_ID="<r2-access-key-id>"
export AWS_SECRET_ACCESS_KEY="<r2-secret-access-key>"

./rust/sol-server/deploy/cloudflare-r2-sync.sh \
  --version v0.3.6 \
  --source /var/lib/sol-auth-cloud/static/sol-public \
  --public-url https://dl.YOUR_DOMAIN
```

> You can also pass `--tool wrangler` if you prefer Cloudflare Wrangler (`wrangler r2 object put`), or `--dry-run` to validate checksums before uploading.

---

## Step 3 — Dual OAuth Redirect URIs (1 minute)

To support both legacy `sslip.io` clients and the new custom domain without interrupting any active sign-in flow:

1. Open your Google Cloud Console → **APIs & Services → Credentials → OAuth 2.0 Client ID**.
2. Keep the existing Authorized redirect URI untouched AND add the new custom domain callback:
   - **Legacy (KEEP):** `https://webui.67-230-181-51.sslip.io/sol-world/v1/auth/oauth/google/callback`
   - **New Brand Domain (ADD):** `https://api.YOUR_DOMAIN/sol-world/v1/auth/oauth/google/callback`
   - **Optional clean root (ADD):** `https://api.YOUR_DOMAIN/v1/auth/oauth/google/callback`
3. Save changes (propagation usually takes < 1 minute).

---

## Step 4 — Resend Email OTP & Admin Global Stats Env (1 minute)

1. In [Resend](https://resend.com), verify your sending domain (`YOUR_DOMAIN`, SPF + DKIM DNS records in Cloudflare) and create a sending-only API key (`re_...`).
2. Generate a strong random operator token for the privacy-safe global analytics endpoint:
   ```bash
   openssl rand -hex 32
   ```
3. Append the following additive variables to `/etc/sol-server/sol-server.env` (`chown root:sol && chmod 0640`):

```dotenv
# Keep existing DB / Google OAuth settings untouched!

# Dual-stack CORS allowlist (keep legacy sslip.io + add custom domain)
SOL_CORS_ORIGINS=https://webui.67-230-181-51.sslip.io,https://api.YOUR_DOMAIN,https://YOUR_DOMAIN

# International Email OTP (Resend API — fail-closed when unset)
SOL_RESEND_API_KEY=re_xxxxxxxxxxxxxxxxxxxxxxxxx
SOL_EMAIL_FROM=Sol Next <no-reply@YOUR_DOMAIN>
# Optional override (must be HTTPS non-private URL):
# SOL_RESEND_API_URL=https://api.resend.com/emails

# Privacy-safe global operator analytics (GET /v1/admin/global-stats)
# Leave unset to fail closed (401); set a 64-hex secret to enable
SOL_ADMIN_STATS_TOKEN=<64-char-random-hex-from-openssl>
```

---

## Step 5 — Zero-Downtime Activation & Verification (1 minute)

1. Install the dual-stack Nginx vhost (without touching the legacy `sslip.io` config):
   ```bash
   sed 's/YOUR_DOMAIN/solnext.ai/g' rust/sol-server/deploy/nginx-custom-domain.conf \
     | sudo tee /etc/nginx/sites-available/sol-custom-domain.conf >/dev/null
   sudo ln -sf /etc/nginx/sites-available/sol-custom-domain.conf \
     /etc/nginx/sites-enabled/sol-custom-domain.conf
   sudo nginx -t && sudo systemctl reload nginx
   ```
2. Deploy the updated `sol-server` binary and restart cleanly (SQLite migrations are 100% additive & idempotent):
   ```bash
   sudo systemctl restart sol-server
   sudo systemctl status sol-server --no-pager
   ```
3. Run the live verification smoke checks:
   ```bash
   # 1. Legacy endpoint still 100% live (zero breakage for v0.3.1 through v0.3.3)
   curl -fsS https://webui.67-230-181-51.sslip.io/sol-world/v1/health

   # 2. Custom brand API live + email_otp advertised as true
   curl -fsS https://api.YOUR_DOMAIN/v1/health
   curl -fsS https://api.YOUR_DOMAIN/v1/auth/providers

   # 3. Branded R2 download edge headers (`no-cache` for latest.json, `immutable` for APKs)
   curl -fsSI https://dl.YOUR_DOMAIN/latest.json
   curl -fsSI https://dl.YOUR_DOMAIN/v0.3.6/Sol-Next-v0.3.6-arm64.apk

   # 4. Privacy-safe global analytics (zero PII, zero IPs, zero emails)
   curl -fsS -H "Authorization: Bearer ${SOL_ADMIN_STATS_TOKEN}" \
     "https://api.YOUR_DOMAIN/v1/admin/global-stats?days=30"
   ```
