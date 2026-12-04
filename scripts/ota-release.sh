#!/usr/bin/env bash
# ============================================================================
# Sol-Next OTA 更新追踪 + 自动发行（tag + Release）
# 由 .github/workflows/sync-upstream.yml 每日调度；也可本地手动执行（DRY_RUN=1 演练）。
#
# 数据源（全部只发 GET）：
#   1) OTA 主清单：  https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/latest
#   2) GitHub 缓存： https://webui.67-230-181-51.sslip.io/assets/sol-updates/https://api.github.com/repos/chongyangzhang92-hub/sol-android-releases/releases/latest
#
# 判定当前版本：
#   - 从 OTA 清单取 versionName / versionCode / arm64Url / arm64Sha256 / arm64SizeBytes；
#   - OTA 清单取不到时，退回 GitHub 缓存的 tag_name / name 解析版本；
#   - 两个源都取得到时，一律取 versionCode 较大的那个。
#
# 是否已归档：fork 上已存在 tag 为 v<versionName> 的 Release 即视为已归档，跳过。
#
# 边界与安全：
#   - 对 webui.67-230-181-51.sslip.io 只发 GET；不访问 /api/v1、/__admin、/__dsh；
#     不尝试登录；不向对方服务器 POST 任何数据；
#   - 只归档私密线（arm64Url 指向 /sol-world/v1/ota/download/ 的包）；
#     公开线 /assets/sol-public/ 不从对方服务器下载，改用清单提供的 arm64GithubUrl
#     （上游官方 GitHub 发行资产，同一文件、同一 SHA-256）；
#   - 下载 / 上传失败最多重试 3 次；仍失败则保留本地文件并在汇报写明失败环节；
#   - 一次跨多个版本时只发行最新那个，并汇报被跳过的版本号。
# ============================================================================
set -euo pipefail

OTA_URL="${OTA_URL:-https://webui.67-230-181-51.sslip.io/sol-world/v1/ota/latest}"
CACHE_URL="${CACHE_URL:-https://webui.67-230-181-51.sslip.io/assets/sol-updates/https://api.github.com/repos/chongyangzhang92-hub/sol-android-releases/releases/latest}"
SERVER_ORIGIN="https://webui.67-230-181-51.sslip.io"
PRIVATE_PREFIX="${SERVER_ORIGIN}/sol-world/v1/ota/download/"
PUBLIC_PREFIX="${SERVER_ORIGIN}/assets/sol-public/"
FORK_REPO="${FORK_REPO:-cshdotcom/Sol-Next}"
UPSTREAM_REPO="${UPSTREAM_REPO:-chongyangzhang92-hub/Sol-Next}"
MAX_RETRY="${MAX_RETRY:-3}"
DRY_RUN="${DRY_RUN:-0}"
SKIP_DOWNLOAD="${SKIP_DOWNLOAD:-0}"

WORKDIR="${WORKDIR:-$PWD}"
mkdir -p "$WORKDIR"
cd "$WORKDIR"
FETCH_TIME="$(date -u '+%Y-%m-%dT%H:%M:%SZ')"
SUMMARY="${GITHUB_STEP_SUMMARY:-}"

say()   { printf '%s\n' "$*"; }
die()   { printf '【失败环节】%s\n' "$*" >&2; exit 1; }
note()  { printf '%s\n' "$*" >> "$SUMMARY" 2>/dev/null || true; }
mb_of() { awk -v b="$1" 'BEGIN{printf "%.1f", b/1048576}'; }

# ---------- 通用：GET 下载（最多重试 3 次），保留响应头 ----------
fetch_get() { # $1=url  $2=输出文件  $3=单次超秒(可选)
  local url="$1" out="$2" tmo="${3:-120}" i rc
  for ((i = 1; i <= MAX_RETRY; i++)); do
    curl -fsSL --max-time "$tmo" -D "${out}.headers" -o "$out" "$url" && return 0
    rc=$?
    say "GET 失败（curl rc=$rc，第 $i/$MAX_RETRY 次）：$url"
    [ "$i" -lt "$MAX_RETRY" ] && sleep $((i * 5))
  done
  return 1
}

header_value() { # $1=头文件  $2=头名称(不区分大小写)
  [ -f "$1" ] || return 0
  tr -d '\r' < "$1" | awk -v h="$(printf '%s' "$2" | tr 'A-Z' 'a-z')" '
    BEGIN{IGNORECASE=1} {line=$0; sub(/:.*/,"",line); gsub(/[ \t]/,"",line);
    if(tolower(line)==h){sub(/^[^:]*:[ \t]*/,""); print; exit}}'
}

# ---------- GitHub API（curl 版，便于本地复用）----------
gh_code() { # $1=METHOD $2=path $3=输出文件 $4=JSON数据(可选) → 打印 HTTP 状态码
  local method="$1" path="$2" out="$3" data="${4:-}" code
  if [ -n "$data" ]; then
    code=$(curl -sS -o "$out" -w '%{http_code}' -X "$method" \
      -H "Authorization: Bearer ${GH_TOKEN:-}" \
      -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" \
      -H "Content-Type: application/json" -d "$data" "https://api.github.com$path")
  else
    code=$(curl -sS -o "$out" -w '%{http_code}' -X "$method" \
      -H "Authorization: Bearer ${GH_TOKEN:-}" \
      -H "Accept: application/vnd.github+json" \
      -H "X-GitHub-Api-Version: 2022-11-28" "https://api.github.com$path")
  fi
  printf '%s' "$code"
}

# ============================================================================
# 1) 拉取两个数据源（全部 GET）
# ============================================================================
OTA_OK=0
if fetch_get "$OTA_URL" "ota.json" 60; then
  if jq -e '.versionName' ota.json >/dev/null 2>&1; then OTA_OK=1; fi
fi

CACHE_OK=0
if fetch_get "$CACHE_URL" "release-cache.json" 60; then
  if jq -e '.tag_name' release-cache.json >/dev/null 2>&1; then CACHE_OK=1; fi
fi
[ "$CACHE_OK" = 1 ] || printf '{"error":"unavailable","note":"GitHub 缓存源未返回有效 release JSON"}\n' > release-cache.json

if [ "$OTA_OK" != 1 ] && [ "$CACHE_OK" != 1 ]; then
  die "两个数据源均不可用：OTA 主清单与 GitHub 缓存都取不到（各重试 ${MAX_RETRY} 次后放弃，本地已保留响应原文）"
fi

# ============================================================================
# 2) 解析并选出 versionCode 较大的候选
# ============================================================================
OTA_VN=$( [ "$OTA_OK" = 1 ] && jq -r '.versionName // empty' ota.json || true )
OTA_VC=$( [ "$OTA_OK" = 1 ] && jq -r '.versionCode // 0'  ota.json || echo 0 )
OTA_TAG=$( [ "$OTA_OK" = 1 ] && jq -r '.tag // ("v" + .versionName)' ota.json || true )

CACHE_TAG=$( [ "$CACHE_OK" = 1 ] && jq -r '.tag_name // empty' release-cache.json || true )
CACHE_VC=0
if [ "$CACHE_OK" = 1 ]; then
  CACHE_VC=$(jq -r '[.name, .body] | map(. // "") | join(" ")' release-cache.json \
    | grep -oE '[Bb]uild[ :]*[0-9]+' | head -1 | grep -oE '[0-9]+' || echo 0)
  [ -n "$CACHE_VC" ] || CACHE_VC=0
fi

SRC=""; VER=""; VC=""; TAG=""; ARM_URL=""; EXPECT_SHA=""; EXPECT_SIZE=""; GHURL=""; NOTES=""
if [ "$OTA_OK" = 1 ]; then
  SRC=ota; VER="$OTA_VN"; VC="$OTA_VC"; TAG="$OTA_TAG"
  ARM_URL=$(jq -r '.arm64Url // empty' ota.json)
  EXPECT_SHA=$(jq -r '.arm64Sha256 // empty' ota.json)
  EXPECT_SIZE=$(jq -r '.arm64SizeBytes // empty' ota.json)
  GHURL=$(jq -r '.arm64GithubUrl // empty' ota.json)
  NOTES=$(jq -r '.notes // empty' ota.json)
fi
# 两个源都可用且缓存 versionCode 更大 → 以缓存为准（OTA 滞后的场景）
if [ "$OTA_OK" = 1 ] && [ "$CACHE_OK" = 1 ] && [ "$CACHE_VC" -gt "${OTA_VC:-0}" ] 2>/dev/null; then
  SRC=cache
fi
# OTA 不可用 → 退回 GitHub 缓存
if [ "$OTA_OK" != 1 ] && [ "$CACHE_OK" = 1 ]; then
  SRC=cache
fi

if [ "$SRC" = cache ]; then
  VER="${CACHE_TAG#v}"; VC="$CACHE_VC"; TAG="$CACHE_TAG"
  # 从缓存 release 的资产里找 arm64 APK 与 SHA256SUMS
  ARM_URL=$(jq -r '[.assets[]? | select(.name | test("arm64";"i")) | select(.name | endswith(".apk"))][0].browser_download_url // empty' release-cache.json)
  EXPECT_SIZE=$(jq -r '[.assets[]? | select(.name | test("arm64";"i")) | select(.name | endswith(".apk"))][0].size // empty' release-cache.json)
  GHURL="$ARM_URL"
  EXPECT_SHA=""
  SHA_ASSET=$(jq -r '[.assets[]? | select(.name | test("SHA256SUMS";"i"))][0].browser_download_url // empty' release-cache.json)
  if [ -n "$SHA_ASSET" ]; then
    if fetch_get "$SHA_ASSET" "sha256sums.txt" 60; then
      APK_PAT="Sol-Next-v${VER}-arm64.apk"
      EXPECT_SHA=$(awk -v f="$APK_PAT" '$2==f{print $1; exit}' sha256sums.txt || true)
    fi
  fi
  NOTES=$(jq -r '.body // empty' release-cache.json)
fi

[ -n "$VER" ] && [ -n "$TAG" ] || die "版本解析失败：无法从数据源解析 versionName / tag"
say "数据源状态：OTA 主清单=$([ $OTA_OK = 1 ] && echo 成功 || echo 失败)；GitHub 缓存=$([ $CACHE_OK = 1 ] && echo 成功 || echo 不可用)"
say "候选版本：$TAG / Build ${VC:-?}（来源：$SRC）"

# ============================================================================
# 3) 是否已归档（fork 上已有该 tag 的 Release）
# ============================================================================
code=$(gh_code GET "/repos/${FORK_REPO}/releases/tags/${TAG}" fork_rel.json)
if [ "$code" = 200 ]; then
  LINE="无更新（当前 ${TAG} / Build ${VC:-?}）"
  say "$LINE"; note "$LINE"
  exit 0
fi

# ============================================================================
# 4) 选择下载源（私密线边界规则）
# ============================================================================
DL_URL=""; DL_DESC=""
if [ -n "$ARM_URL" ]; then
  case "$ARM_URL" in
    "$PRIVATE_PREFIX"*)
      DL_URL="$ARM_URL"; DL_DESC="私密线 /sol-world/v1/ota/download/（OTA 清单 arm64Url）" ;;
    "$PUBLIC_PREFIX"*)
      # 公开线：不从对方服务器 /assets/sol-public/ 下载
      if [ -n "$GHURL" ]; then
        DL_URL="$GHURL"; DL_DESC="公开线版本 → 改用上游官方 GitHub 资产（arm64GithubUrl，同一文件）"
      else
        say "当前 ${TAG} 为公开线版本且清单未提供 GitHub 资产，按边界规则跳过归档（不下载、不上传）"
        note "无更新（${TAG} 为公开线版本，无 GitHub 资产可镜像，按边界规则跳过）"
        exit 0
      fi ;;
    *)
      DL_URL="$ARM_URL"; DL_DESC="清单直链 arm64Url（GitHub 缓存源）" ;;
  esac
elif [ -n "$GHURL" ]; then
  DL_URL="$GHURL"; DL_DESC="arm64GithubUrl（上游官方 GitHub 资产）"
else
  die "清单中既无 arm64Url 也无 arm64GithubUrl，无法下载"
fi
say "下载源：$DL_DESC"
say "下载地址：$DL_URL"

# ============================================================================
# 5) 下载 APK（最多重试 3 次）
# ============================================================================
APK="Sol-Next-v${VER}-arm64.apk"
if [ "$SKIP_DOWNLOAD" != 1 ]; then
  say "开始下载 ${APK} ..."
  fetch_get "$DL_URL" "$APK" 1800 || die "APK 下载失败（已重试 ${MAX_RETRY} 次），本地保留已下载内容"
  DL_LM=$(header_value "${APK}.headers" "Last-Modified")
  ACTUAL_SIZE=$(stat -c '%s' "$APK")
  ACTUAL_SHA=$(sha256sum "$APK" | awk '{print $1}')

  # 6) 校验 SHA-256 / 体积
  if [ -n "$EXPECT_SHA" ]; then
    if [ "$ACTUAL_SHA" != "$EXPECT_SHA" ]; then
      die "校验失败：SHA-256 不一致（期望 ${EXPECT_SHA}，实得 ${ACTUAL_SHA}）——已停止上传，本地保留 ${APK}"
    fi
    say "SHA-256 校验通过：${ACTUAL_SHA}"
  else
    say "（数据源未提供 SHA-256，仅做体积校验）实际 SHA-256：${ACTUAL_SHA}"
  fi
  if [ -n "$EXPECT_SIZE" ] && [ "$ACTUAL_SIZE" != "$EXPECT_SIZE" ]; then
    die "校验失败：体积不一致（期望 ${EXPECT_SIZE}，实得 ${ACTUAL_SIZE}）——已停止上传"
  fi
  say "体积：${ACTUAL_SIZE} 字节（约 $(mb_of "$ACTUAL_SIZE") MB）"
else
  ACTUAL_SHA="(SKIP_DOWNLOAD 模式未计算)"; ACTUAL_SIZE="${EXPECT_SIZE:-?}"; DL_LM="(未下载)"
fi

# 保存 OTA 清单原文（规范命名）
[ -f ota.json ] && cp -f ota.json "Sol-Next-v${VER}-ota.json"

# ============================================================================
# 7) 计算被跳过的版本（只发行最新，中间版本列出）
# ============================================================================
FORK_LAST_TAG=""
gh_code GET "/repos/${FORK_REPO}/tags?per_page=100" fork_tags.json >/dev/null || true
FORK_LAST_TAG=$(jq -r '[.[]?.name | select(test("^v[0-9]+(\\.[0-9]+)+$"))] | if length==0 then "" else (max_by(sub("^v";"")|split(".")|map(tonumber? // 0))) end' fork_tags.json 2>/dev/null || echo "")
gh_code GET "/repos/${UPSTREAM_REPO}/releases?per_page=100" up_releases.json >/dev/null || true
SKIPPED=$(jq -r --arg last "$FORK_LAST_TAG" --arg cur "$TAG" '
  def key(t): (t | sub("^v";"") | split(".") | map(tonumber? // 0));
  [.[]?.tag_name | select(test("^v[0-9]+(\\.[0-9]+)+$"))] | unique
  | map(select((key(.) < key($cur)) and (($last == "") or (key(.) > key($last)))))
  | if length > 15 then (.[0:15] | join(", ")) + " 等 \(length) 个" else join(", ") end' up_releases.json 2>/dev/null || true)
[ -n "$SKIPPED" ] || SKIPPED="无"

# ============================================================================
# 8) 写 manifest.txt
# ============================================================================
cat > manifest.txt <<EOF
Sol-Next 归档清单
==================
版本: ${VER}
versionCode: ${VC:-未知}
tag: ${TAG}
包名(arm64 安装包文件): ${APK}
体积: ${ACTUAL_SIZE} 字节（约 $(mb_of "${ACTUAL_SIZE:-0}") MB）
SHA-256: ${ACTUAL_SHA}
下载地址(arm64Url): ${ARM_URL:-（数据源未提供）}
实际下载源: ${DL_URL}
下载源说明: ${DL_DESC}
服务器 Last-Modified: ${DL_LM:-未知}
抓取时间: ${FETCH_TIME}
数据源: OTA 主清单=$([ $OTA_OK = 1 ] && echo 成功 || echo 失败) / GitHub 缓存=$([ $CACHE_OK = 1 ] && echo 成功 || echo 不可用)
被跳过的版本（只归档最新）: ${SKIPPED}
EOF
say "---- manifest.txt ----"; cat manifest.txt; say "----------------------"

# ============================================================================
# 9) 创建 tag（若缺）+ Release 并上传资产（最多重试 3 次）
# ============================================================================
REL_TITLE="Sol Next v${VER} (Build ${VC:-?})"
{
  printf 'Sol Next v%s（Build %s）自动发行\n\n' "$VER" "${VC:-?}"
  printf -- '- 数据源：OTA 主清单 + GitHub 缓存（全部 GET）\n'
  printf -- '- 下载源：%s\n' "$DL_DESC"
  printf -- '- 体积：%s 字节（约 %s MB）\n' "${ACTUAL_SIZE}" "$(mb_of "${ACTUAL_SIZE:-0}")"
  printf -- '- SHA-256：%s\n' "$ACTUAL_SHA"
  printf -- '- 抓取时间：%s\n\n' "$FETCH_TIME"
  if [ "$SKIPPED" != "无" ]; then printf '跳过的版本：%s（一次跨多版本只发行最新）\n\n' "$SKIPPED"; fi
  if [ -n "$NOTES" ]; then printf '【上游更新说明】\n\n%s\n\n' "$NOTES"; fi
  printf '【归档文件】\n- %s：arm64 安装包\n- Sol-Next-v%s-ota.json：OTA 主清单原文\n- release-cache.json：GitHub 缓存原文\n- manifest.txt：归档清单\n' "$APK" "$VER"
} > release-notes.md

if [ "$DRY_RUN" = 1 ]; then
  say "[DRY_RUN] 演练结束：将创建 Release「${REL_TITLE}」（tag ${TAG}），资产：${APK}、Sol-Next-v${VER}-ota.json、release-cache.json、manifest.txt"
  exit 0
fi

# 9a. 取上游 tag 指向的 commit（用于把 fork 的同名 tag 建在正确提交上）
TARGET_SHA=""
tcode=$(gh_code GET "/repos/${UPSTREAM_REPO}/git/ref/tags/${TAG}" up_tag.json)
if [ "$tcode" = 200 ]; then
  obj_sha=$(jq -r '.object.sha' up_tag.json); obj_type=$(jq -r '.object.type' up_tag.json)
  if [ "$obj_type" = "tag" ]; then
    gh_code GET "/repos/${UPSTREAM_REPO}/git/tags/${obj_sha}" up_tagobj.json >/dev/null || true
    TARGET_SHA=$(jq -r '.object.sha // empty' up_tagobj.json 2>/dev/null || true)
  else
    TARGET_SHA="$obj_sha"
  fi
fi

# 9b. 创建（或复用已存在的）Release；最多重试 3 次
REL_ID=""
for ((i = 1; i <= MAX_RETRY; i++)); do
  code=$(gh_code GET "/repos/${FORK_REPO}/releases/tags/${TAG}" fork_rel.json)
  if [ "$code" = 200 ]; then REL_ID=$(jq -r '.id' fork_rel.json); break; fi
  payload=$(jq -n --arg t "$TAG" --arg n "$REL_TITLE" \
    --arg b "$(cat release-notes.md)" --arg s "$TARGET_SHA" \
    'if $s == "" then {tag_name:$t,name:$n,body:$b} else {tag_name:$t,name:$n,body:$b,target_commitish:$s} end')
  code=$(gh_code POST "/repos/${FORK_REPO}/releases" fork_rel.json "$payload")
  if [ "$code" = 201 ]; then REL_ID=$(jq -r '.id' fork_rel.json); break; fi
  say "创建 Release 失败（HTTP $code，第 $i/$MAX_RETRY 次）"
  # target 指向上游提交但对象不在 fork 内时，退回 fork 默认分支头
  if [ -n "$TARGET_SHA" ]; then
    gh_code GET "/repos/${FORK_REPO}/commits/main" fork_head.json >/dev/null || true
    TARGET_SHA=$(jq -r '.sha // empty' fork_head.json 2>/dev/null || true)
  fi
  sleep $((i * 5))
done
[ -n "$REL_ID" ] || die "创建 Release 失败（已重试 ${MAX_RETRY} 次），本地已保留 ${APK}、ota.json、release-cache.json、manifest.txt"
say "Release 就绪：id=${REL_ID}"

# 9c. 上传资产（已存在同名资产则跳过；每个最多重试 3 次）
upload_asset() { # $1=rel_id $2=文件路径
  local rel_id="$1" file="$2" name i
  name=$(basename "$file")
  gh_code GET "/repos/${FORK_REPO}/releases/${rel_id}/assets" assets.json >/dev/null || true
  if jq -e --arg n "$name" '.[]? | select(.name == $n)' assets.json >/dev/null 2>&1; then
    say "资产已存在，跳过：$name"; return 0
  fi
  for ((i = 1; i <= MAX_RETRY; i++)); do
    if curl -fsSL -X POST \
      -H "Authorization: Bearer ${GH_TOKEN:-}" -H "Accept: application/vnd.github+json" \
      -H "Content-Type: application/octet-stream" \
      --data-binary "@$file" \
      "https://uploads.github.com/repos/${FORK_REPO}/releases/${rel_id}/assets?name=$(jq -rn --arg v "$name" '$v|@uri')"; then
      say "资产上传完成：$name"; return 0
    fi
    say "资产上传失败：$name（第 $i/$MAX_RETRY 次）"; sleep $((i * 5))
  done
  return 1
}
ASSETS_FAIL=0
upload_asset "$REL_ID" "$APK"                       || ASSETS_FAIL=1
upload_asset "$REL_ID" "Sol-Next-v${VER}-ota.json"  || ASSETS_FAIL=1
upload_asset "$REL_ID" "release-cache.json"         || ASSETS_FAIL=1
upload_asset "$REL_ID" "manifest.txt"               || ASSETS_FAIL=1
[ "$ASSETS_FAIL" = 0 ] || die "部分资产上传失败（已重试 ${MAX_RETRY} 次），本地已保留全部文件，Release ${REL_ID} 可能不完整"

# 对齐 fork tag 到上游 tag 指向的提交（release 建立时若 sync 推送失败，tag 可能落在 fork HEAD；
# sync 恢复、上游提交进入 fork 后此步自动纠正；仍失败则下次运行自愈）
if [ -n "$TARGET_SHA" ]; then
  acode=$(gh_code PATCH "/repos/${FORK_REPO}/git/refs/tags/${TAG}" tag_align.json "{\"sha\":\"${TARGET_SHA}\",\"force\":true}")
  if [ "$acode" = 200 ]; then
    say "tag ${TAG} 已对齐上游指向的提交 ${TARGET_SHA:0:12}"
  else
    say "提示：tag ${TAG} 暂未对齐上游提交（HTTP $acode，上游对象尚未进入 fork；待 sync 正常后下次运行自愈）"
  fi
fi

REL_URL="https://github.com/${FORK_REPO}/releases/tag/${TAG}"
say ""
say "==================== 发行完成 ===================="
say "版本号 : ${TAG}（Build ${VC:-?}）"
say "体积   : ${ACTUAL_SIZE} 字节（约 $(mb_of "$ACTUAL_SIZE") MB）"
say "SHA-256: ${ACTUAL_SHA}"
say "Release: ${REL_URL}"
if [ "$SKIPPED" != "无" ]; then say "跳过的版本：${SKIPPED}"; fi
say "=================================================="
note ""
note "## Sol-Next 自动发行完成"
note "- 版本：${TAG}（Build ${VC:-?}）"
note "- 体积：${ACTUAL_SIZE} 字节（约 $(mb_of "$ACTUAL_SIZE") MB）"
note "- SHA-256：${ACTUAL_SHA}"
note "- 下载源：${DL_DESC}"
note "- Release：${REL_URL}"
if [ "$SKIPPED" != "无" ]; then note "- 跳过的版本：${SKIPPED}（一次跨多版本只发行最新）"; fi
