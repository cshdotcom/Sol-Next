#!/usr/bin/env bash
# =============================================================================
# Sol Next Cloudflare R2 Release Sync Script
# =============================================================================
# Uploads versioned Android APKs, `sol-bridge-*` desktop binaries,
# `SHA256SUMS.txt`, and `latest.json` to Cloudflare R2 with strict SHA-256
# verification and optimal CDN `Cache-Control` headers:
#   - `latest.json`             -> `no-cache, must-revalidate`
#   - Versioned APKs & binaries -> `public, max-age=31536000, immutable`
#   - `SHA256SUMS.txt`          -> `public, max-age=31536000, immutable` (versioned)
#
# Supports BOTH:
#   1. AWS CLI v2 S3-compatible R2 endpoint (`aws s3 cp`, default when `aws` is found)
#   2. Cloudflare Wrangler CLI (`wrangler r2 object put`)
#
# Usage:
#   R2_BUCKET=sol-next-releases \
#   CF_ACCOUNT_ID=<32-char-account-id> \
#   AWS_ACCESS_KEY_ID=<r2-key-id> \
#   AWS_SECRET_ACCESS_KEY=<r2-secret> \
#   ./cloudflare-r2-sync.sh --version v0.3.6 --source /var/lib/sol-auth-cloud/static/sol-public
#
# Optional flags:
#   --tool auto|aws|wrangler     Upload backend (default: auto)
#   --public-url https://dl.YOUR_DOMAIN   Verify live uploaded files & headers after sync
#   --dry-run                    Verify local SHA-256 sums and print commands without uploading
# =============================================================================

set -euo pipefail

VERSION="${SOL_RELEASE_VERSION:-}"
SOURCE_DIR="${SOL_OTA_ROOT:-/var/lib/sol-auth-cloud/static/sol-public}"
R2_BUCKET="${R2_BUCKET:-}"
CF_ACCOUNT_ID="${CF_ACCOUNT_ID:-}"
SYNC_TOOL="${SYNC_TOOL:-auto}"
R2_PUBLIC_URL="${R2_PUBLIC_URL:-}"
DRY_RUN=0

usage() {
  cat <<'EOF'
Usage: cloudflare-r2-sync.sh [options]

Options:
  --version <tag>          Release tag directory (default: tag from latest.json)
  --source <dir>           Local OTA root containing latest.json and <tag>/ (default: /var/lib/sol-auth-cloud/static/sol-public)
  --bucket <name>          Cloudflare R2 bucket name (or set R2_BUCKET env var)
  --account-id <id>        Cloudflare Account ID for S3 endpoint (or set CF_ACCOUNT_ID env var)
  --tool <auto|aws|wrangler>  Upload tool (default: auto)
  --public-url <url>       Optional public R2 custom domain (e.g. https://dl.solnext.app) for post-upload verification
  --dry-run                Verify SHA-256 locally and print upload plan without writing to R2
  -h, --help               Show this help
EOF
}

while [[ $# -gt 0 ]]; do
  case "$1" in
    --version)     VERSION="$2"; shift 2 ;;
    --source)      SOURCE_DIR="$2"; shift 2 ;;
    --bucket)      R2_BUCKET="$2"; shift 2 ;;
    --account-id)  CF_ACCOUNT_ID="$2"; shift 2 ;;
    --tool)        SYNC_TOOL="$2"; shift 2 ;;
    --public-url)  R2_PUBLIC_URL="${2%/}"; shift 2 ;;
    --dry-run)     DRY_RUN=1; shift ;;
    -h|--help)     usage; exit 0 ;;
    *)             echo "ERROR: unknown argument: $1" >&2; usage; exit 1 ;;
  esac
done

if [[ -z "${R2_BUCKET}" ]]; then
  echo "ERROR: R2_BUCKET (or --bucket) is required." >&2
  exit 1
fi

LATEST_JSON="${SOURCE_DIR%/}/latest.json"
if [[ ! -f "${LATEST_JSON}" ]]; then
  echo "Missing OTA manifest: ${LATEST_JSON}" >&2
  exit 1
fi
manifest_tag=$(sed -nE 's/.*"tag"[[:space:]]*:[[:space:]]*"([^"]+)".*/\1/p' "${LATEST_JSON}")
VERSION="${VERSION:-${manifest_tag}}"
if [[ "${VERSION}" != "${manifest_tag}" ]]; then
  echo "Release tag does not match latest.json" >&2
  exit 1
fi

if [[ ! "${VERSION}" =~ ^v[0-9]+\.[0-9]+\.[0-9]+([-.][A-Za-z0-9]+)*$ ]]; then
  echo "ERROR: invalid release tag '${VERSION}' (expected e.g. v0.3.6)." >&2
  exit 1
fi

RELEASE_DIR="${SOURCE_DIR%/}/${VERSION}"
SUMS_FILE="${RELEASE_DIR}/SHA256SUMS.txt"

if [[ ! -d "${RELEASE_DIR}" ]]; then
  echo "ERROR: release directory not found: ${RELEASE_DIR}" >&2
  exit 1
fi

# Portable SHA-256 helper (works on Linux `sha256sum` and macOS `shasum -a 256`)
calc_sha256() {
  local file="$1"
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "${file}" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "${file}" | awk '{print $1}'
  else
    echo "ERROR: neither sha256sum nor shasum is installed." >&2
    exit 1
  fi
}

# Resolve upload backend
if [[ "${SYNC_TOOL}" == "auto" ]]; then
  if command -v aws >/dev/null 2>&1; then
    SYNC_TOOL="aws"
  elif command -v wrangler >/dev/null 2>&1; then
    SYNC_TOOL="wrangler"
  else
    echo "ERROR: neither 'aws' nor 'wrangler' CLI found in PATH." >&2
    exit 1
  fi
fi

if [[ "${SYNC_TOOL}" == "aws" ]]; then
  if [[ -z "${CF_ACCOUNT_ID}" ]]; then
    echo "ERROR: CF_ACCOUNT_ID (or --account-id) is required when using aws s3 cp." >&2
    exit 1
  fi
  R2_ENDPOINT="https://${CF_ACCOUNT_ID}.r2.cloudflarestorage.com"
elif [[ "${SYNC_TOOL}" != "wrangler" ]]; then
  echo "ERROR: unsupported --tool '${SYNC_TOOL}' (use auto, aws, or wrangler)." >&2
  exit 1
fi

echo "==> Validating local release artifacts in ${RELEASE_DIR}"

# Collect versioned APKs and sol-bridge-* binaries
ARTIFACTS=()
while IFS= read -r -d '' f; do
  ARTIFACTS+=("${f}")
done < <(
  find "${RELEASE_DIR}" -maxdepth 1 -type f \
    \( -name 'Sol-Next-*.apk' -o -name 'sol-bridge-*' \) -print0 | sort -z
)

if [[ ${#ARTIFACTS[@]} -eq 0 ]]; then
  echo "ERROR: no Sol-Next-*.apk or sol-bridge-* artifacts found in ${RELEASE_DIR}" >&2
  exit 1
fi

# Verify SHA256SUMS.txt before uploading anything (fail closed on mismatch!)
if [[ -f "${SUMS_FILE}" ]]; then
  echo "==> Verifying SHA-256 checksums against ${SUMS_FILE}"
  while IFS= read -r line; do
    [[ -z "${line}" || "${line}" =~ ^[[:space:]]*# ]] && continue
    expected_hash="$(awk '{print $1}' <<< "${line}")"
    fname="$(awk '{print $2}' <<< "${line}" | sed 's/^\*//')"
    target="${RELEASE_DIR}/${fname}"
    if [[ ! -f "${target}" ]]; then
      echo "ERROR: file listed in SHA256SUMS.txt is missing: ${target}" >&2
      exit 1
    fi
    actual_hash="$(calc_sha256 "${target}")"
    if [[ "${actual_hash}" != "${expected_hash}" ]]; then
      echo "ERROR: SHA-256 mismatch for ${fname}!" >&2
      echo "  expected: ${expected_hash}" >&2
      echo "  actual:   ${actual_hash}" >&2
      exit 1
    fi
    echo "    OK  ${fname} (${actual_hash:0:16}...)"
  done < "${SUMS_FILE}"
else
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    echo "WARN: ${SUMS_FILE} not found; [dry-run] computing checksums in memory (no files written to ${RELEASE_DIR}):"
    for f in "${ARTIFACTS[@]}"; do
      h="$(calc_sha256 "${f}")"
      echo "    [dry-run] ${h}  $(basename "${f}")"
    done
  else
    echo "WARN: ${SUMS_FILE} not found; generating fresh checksums locally for verification."
    TMP_SUMS="$(mktemp)"
    trap 'rm -f "${TMP_SUMS}"' EXIT
    for f in "${ARTIFACTS[@]}"; do
      h="$(calc_sha256 "${f}")"
      printf '%s  %s\n' "${h}" "$(basename "${f}")" >> "${TMP_SUMS}"
    done
    mv "${TMP_SUMS}" "${SUMS_FILE}"
    trap - EXIT
    echo "    Generated ${SUMS_FILE}"
  fi
fi

# Validate latest.json is well-formed JSON
if command -v python3 >/dev/null 2>&1; then
  python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "${LATEST_JSON}"
elif command -v jq >/dev/null 2>&1; then
  jq empty "${LATEST_JSON}"
fi
echo "    OK  latest.json is valid JSON"

content_type_for() {
  case "$1" in
    *.apk)  echo "application/vnd.android.package-archive" ;;
    *.json) echo "application/json; charset=utf-8" ;;
    *.txt|*.sha256) echo "text/plain; charset=utf-8" ;;
    *)      echo "application/octet-stream" ;;
  esac
}

upload_object() {
  local local_file="$1"
  local remote_key="$2"
  local cache_control="$3"
  local content_type
  content_type="$(content_type_for "${local_file}")"

  echo "==> Uploading ${remote_key} (Cache-Control: ${cache_control})"
  if [[ "${DRY_RUN}" -eq 1 ]]; then
    echo "    [dry-run] tool=${SYNC_TOOL} bucket=${R2_BUCKET} key=${remote_key} type=${content_type}"
    return 0
  fi

  if [[ "${SYNC_TOOL}" == "aws" ]]; then
    aws s3 cp "${local_file}" "s3://${R2_BUCKET}/${remote_key}" \
      --endpoint-url "${R2_ENDPOINT}" \
      --region auto \
      --content-type "${content_type}" \
      --cache-control "${cache_control}" \
      --no-progress
  else
    wrangler r2 object put "${R2_BUCKET}/${remote_key}" \
      --file "${local_file}" \
      --content-type "${content_type}" \
      --cache-control "${cache_control}" \
      --remote
  fi
}

IMMUTABLE_CC="public, max-age=31536000, immutable"
NOCACHE_CC="no-cache, must-revalidate"

# 1. Upload versioned binaries FIRST (so latest.json never points to missing objects!)
for f in "${ARTIFACTS[@]}"; do
  base="$(basename "${f}")"
  upload_object "${f}" "${VERSION}/${base}" "${IMMUTABLE_CC}"
done

# 2. Upload versioned SHA256SUMS.txt
upload_object "${SUMS_FILE}" "${VERSION}/SHA256SUMS.txt" "${IMMUTABLE_CC}"

# 3. Upload latest.json LAST (atomic activation!) with strict no-cache
upload_object "${LATEST_JSON}" "latest.json" "${NOCACHE_CC}"

# 4. Optional post-upload HTTP verification against public custom domain
if [[ -n "${R2_PUBLIC_URL}" && "${DRY_RUN}" -eq 0 ]]; then
  echo "==> Verifying live R2 edge responses at ${R2_PUBLIC_URL}"
  curl -fsSI "${R2_PUBLIC_URL}/latest.json" | grep -iE '^(HTTP/|cache-control:|content-type:)'
  local_latest_sha="$(calc_sha256 "${LATEST_JSON}")"
  remote_latest_sha="$(curl -fsSL "${R2_PUBLIC_URL}/latest.json" | (command -v sha256sum >/dev/null && sha256sum || shasum -a 256) | awk '{print $1}')"
  if [[ "${local_latest_sha}" != "${remote_latest_sha}" ]]; then
    echo "ERROR: live latest.json SHA-256 mismatch (local=${local_latest_sha}, remote=${remote_latest_sha})" >&2
    exit 1
  fi
  echo "    OK  live latest.json matches local SHA-256 (${local_latest_sha:0:16}...)"
fi

echo "==> Done! R2 sync complete for ${VERSION} using ${SYNC_TOOL}."
