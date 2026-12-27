#!/usr/bin/env bash
# 上游 Release 全量镜像（由 .github/workflows/sync-upstream.yml 的 mirror-release job 调用）：
#   把上游 $UPSTREAM 的 release 资产自动镜像到本 fork：
#   1) fork 无同名 tag 的 Release  → 新建（标题/正文取自上游，正文加镜像说明）
#   2) fork 已有同名 tag 的 Release → 只补传缺失的资产（与 ota-release 产出共存不冲突）
#   3) 不硬编码资产清单：上游发什么镜像什么（universal / ipa / apk / snd.gz 等自动识别）
#   4) fork 源码有差异时存在 fork-<tag> 发行（source-divergence.sh 创建）→ 同一批下载文件
#      两边都传，上游资产一个不落
#   5) 两阶段搬运：先传关键小资产（apk/ipa/bridge/校验/演示等），再传大快照（.snd.gz），
#      保证重要文件尽快到位；大文件靠多次运行断点续传补齐
#   6) 每次最多镜像 $MAX_RELEASES 个（最新优先）；上游历史积压可手动 dispatch 传大 max_releases 补齐
# 边界：只发 GET 读上游公开 API 与资产下载 URL；上传仅写本 fork 的 Release。
#       下载/上传重试+停滞检测（60 秒 <10KB/s 断开）；失败保留已下载文件为 workflow artifact 供续传。
set -euo pipefail

UPSTREAM="${UPSTREAM:-chongyangzhang92-hub/codex-go}"
FORK="${FORK:-cshdotcom/Sol-Next}"
MAX_RELEASES="${MAX_RELEASES:-1}"
ASSET_DIR="${WORKDIR:-${RUNNER_TEMP:-/tmp}}/mirror-assets"

CURL_OPTS=(-fL --retry 5 --retry-delay 10 --retry-all-errors --connect-timeout 30 --speed-limit 10240 --speed-time 60)
api() { gh api "$1" ${2:+--jq "$2"}; }

# 下载一组资产（参数=资产名列表），带进度行与失败重试
dl_assets() {
  local TAG="$1" JSON="$2"; shift 2
  local NAMES=("$@")
  local DIR="$ASSET_DIR/$TAG"
  mkdir -p "$DIR"
  local URLS
  URLS=$(jq -r --argjson names "$(printf '%s\n' "${NAMES[@]}" | jq -R . | jq -s .)" \
    '.assets[] | select(.name as $n | $names | index($n)) | .browser_download_url' "$JSON")
  echo "$URLS" | xargs -P4 -I{} sh -c '
    f="$1/$(basename "$2")"
    if curl '"${CURL_OPTS[*]}"' -o "$f" "$2" 2>>"$1/dl-errors.log"; then
      echo "  ⬇ $(du -m "$f" | cut -f1)MB  $(basename "$2")"
    else
      echo "$2" >> "$1/failed.txt"
    fi
  ' sh "$DIR" {}
  if [ -f "$DIR/failed.txt" ]; then
    echo "  首轮失败 $(grep -c . "$DIR/failed.txt") 个，串行断点续传..."
    while read -r u; do
      [ -z "$u" ] && continue
      curl "${CURL_OPTS[@]}" -C - -o "$DIR/$(basename "$u")" "$u" 2>>"$DIR/dl-errors.log" \
        || echo "  仍失败: $u"
      sleep 2
    done < "$DIR/failed.txt"
    tail -5 "$DIR/dl-errors.log" 2>/dev/null || true
  fi
}

# 上传已下载资产到目标 release（$TAG，fork-<tag> 存在则同传）
up_assets() {
  local TAG="$1" FTAG="$2"
  local DIR="$ASSET_DIR/$TAG"
  local FILES
  FILES=$(find "$DIR" -maxdepth 1 -type f ! -name "dl-errors.log" -printf '%f\n' 2>/dev/null || true)
  [ -n "$FILES" ] || { echo "  （无可上传文件）"; return 0; }
  ( cd "$DIR" && echo "$FILES" | xargs gh release upload "$TAG" --repo "$FORK" --clobber )
  if [ -n "$FTAG" ]; then
    ( cd "$DIR" && echo "$FILES" | xargs gh release upload "$FTAG" --repo "$FORK" --clobber )
  fi
}

# 按最新优先取上游 release tag 列表
mapfile -t TAGS < <(api "repos/$UPSTREAM/releases?per_page=100" '.[].tag_name')
echo "上游 releases（新→旧）共 ${#TAGS[@]} 个，本次最多镜像 $MAX_RELEASES 个"

MIRRORED=0
for TAG in "${TAGS[@]}"; do
  [ "$MIRRORED" -ge "$MAX_RELEASES" ] && break
  echo "==================== $TAG ===================="

  # fork-<tag>：fork 源码有差异时由 source-divergence.sh 创建，资产同样要一个不落
  FTAG=""
  if gh release view "fork-$TAG" --repo "$FORK" >/dev/null 2>&1; then FTAG="fork-$TAG"; fi
  [ -n "$FTAG" ] && echo "检测到 $FTAG 发行 → 资产双份补齐"

  UP_JSON="$(mktemp)"
  api "repos/$UPSTREAM/releases/tags/$TAG" > "$UP_JSON"
  UP_NAME="$(jq -r .name "$UP_JSON")"
  UP_BODY="$(jq -r .body "$UP_JSON")"
  mapfile -t UP_ASSETS < <(jq -r '.assets[].name' "$UP_JSON")

  if gh release view "$TAG" --repo "$FORK" >/dev/null 2>&1; then
    echo "fork 已有 Release $TAG → 只补传缺失资产"
    gh release view "$TAG" --repo "$FORK" --json assets --jq '.assets[].name' | sort > /tmp/have.txt
  else
    echo "fork 没有 Release $TAG → 新建镜像 Release"
    NOTES="$(mktemp)"
    { echo "🔁 镜像自上游 [$UPSTREAM@$TAG](https://github.com/$UPSTREAM/releases/tag/$TAG)"
      echo
      echo "$UP_BODY"; } > "$NOTES"
    gh release create "$TAG" --repo "$FORK" --title "${UP_NAME:-$TAG}" --notes-file "$NOTES"
    : > /tmp/have.txt
  fi
  printf '%s\n' "${UP_ASSETS[@]}" | sort > /tmp/up.txt
  mapfile -t TODO < <(comm -23 /tmp/up.txt /tmp/have.txt)
  if [ -n "$FTAG" ]; then
    gh release view "$FTAG" --repo "$FORK" --json assets --jq '.assets[].name' | sort > /tmp/fhave.txt
    mapfile -t FTODO < <(comm -23 /tmp/up.txt /tmp/fhave.txt)
    printf '%s\n' "${TODO[@]:-}" "${FTODO[@]:-}" | sed '/^$/d' | sort -u > /tmp/todo.txt
    mapfile -t TODO < /tmp/todo.txt
  fi

  if [ "${#TODO[@]}" -eq 0 ]; then
    echo "$TAG: 资产已齐全，跳过"
    MIRRORED=$((MIRRORED+1))
    continue
  fi

  # 两阶段：关键小资产优先，.snd.gz 大快照垫后
  SMALL=(); BIG=()
  for n in "${TODO[@]}"; do
    case "$n" in *.snd.gz) BIG+=("$n") ;; *) SMALL+=("$n") ;; esac
  done
  echo "需补 ${#TODO[@]} 个 = 关键 ${#SMALL[@]} + 大快照 ${#BIG[@]}"

  if [ "${#SMALL[@]}" -gt 0 ]; then
    echo "--- 阶段1: 关键资产 ${SMALL[*]}"
    dl_assets "$TAG" "$UP_JSON" "${SMALL[@]}"
    up_assets "$TAG" "$FTAG"
    rm -rf "$ASSET_DIR/$TAG"
  fi
  if [ "${#BIG[@]}" -gt 0 ]; then
    echo "--- 阶段2: 大快照 ${#BIG[@]} 个（可跨多次运行续传）"
    dl_assets "$TAG" "$UP_JSON" "${BIG[@]}"
    up_assets "$TAG" "$FTAG"
    rm -rf "$ASSET_DIR/$TAG"
  fi

  GOT=$(gh release view "$TAG" --repo "$FORK" --json assets --jq '.assets | length')
  echo "✅ $TAG: fork 现有 $GOT/${#UP_ASSETS[@]} 个资产（缺的下次运行自动续补）"
  MIRRORED=$((MIRRORED+1))
done

echo "本次共镜像 $MIRRORED 个 release"
