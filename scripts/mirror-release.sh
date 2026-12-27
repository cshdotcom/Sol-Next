#!/usr/bin/env bash
# 上游 Release 全量镜像（由 .github/workflows/sync-upstream.yml 的 mirror-release job 调用）：
#   把上游 $UPSTREAM 的 release 资产自动镜像到本 fork：
#   1) fork 无同名 tag 的 Release  → 新建（标题/正文取自上游，正文加镜像说明）
#   2) fork 已有同名 tag 的 Release → 只补传缺失的资产（与 ota-release 产出共存不冲突）
#   3) 不硬编码资产清单：上游发什么镜像什么（universal / ipa / apk / snd.gz 等自动识别）
#   4) 每次最多镜像 $MAX_RELEASES 个（最新优先）；上游历史积压可手动 dispatch 传大 max_releases 补齐
# 边界：只发 GET 读上游公开 API 与资产下载 URL；上传仅写本 fork 的 Release。
#       下载/上传各最多重试 3 次；失败保留已下载文件为 workflow artifact 供人工续传。
set -euo pipefail

UPSTREAM="${UPSTREAM:-chongyangzhang92-hub/codex-go}"
FORK="${FORK:-cshdotcom/Sol-Next}"
MAX_RELEASES="${MAX_RELEASES:-1}"
ASSET_DIR="${WORKDIR:-${RUNNER_TEMP:-/tmp}}/mirror-assets"

api() { gh api "$1" ${2:+--jq "$2"}; }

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
  echo "上游资产 ${#UP_ASSETS[@]} 个: ${UP_ASSETS[*]:0:5}..."

  if gh release view "$TAG" --repo "$FORK" >/dev/null 2>&1; then
    echo "fork 已有 Release $TAG → 只补传缺失资产"
    gh release view "$TAG" --repo "$FORK" --json assets --jq '.assets[].name' | sort > /tmp/fork_assets.txt
    printf '%s\n' "${UP_ASSETS[@]}" | sort > /tmp/up_assets.txt
    mapfile -t TODO < <(comm -23 /tmp/up_assets.txt /tmp/fork_assets.txt)
  else
    echo "fork 没有 Release $TAG → 新建镜像 Release"
    NOTES="$(mktemp)"
    { echo "🔁 镜像自上游 [$UPSTREAM@$TAG](https://github.com/$UPSTREAM/releases/tag/$TAG)"
      echo
      echo "$UP_BODY"; } > "$NOTES"
    # tag 若不存在会自动建在默认分支 HEAD（fork main 与上游 main 保持同步，等价）
    gh release create "$TAG" --repo "$FORK" --title "${UP_NAME:-$TAG}" --notes-file "$NOTES"
    TODO=("${UP_ASSETS[@]}")
  fi

  # fork-<tag> 发行缺失的资产并入 TODO（一次下载，两边都传）
  if [ -n "$FTAG" ]; then
    gh release view "$FTAG" --repo "$FORK" --json assets --jq '.assets[].name' | sort > /tmp/ftag_assets.txt
    printf '%s\n' "${UP_ASSETS[@]}" | sort > /tmp/up_assets.txt
    mapfile -t FTODO < <(comm -23 /tmp/up_assets.txt /tmp/ftag_assets.txt)
    echo "$FTAG 缺失 ${#FTODO[@]} 个"
    if [ "${#FTODO[@]}" -gt 0 ]; then
      # 合并去重（TODO 可能与 FTODO 重叠，同一下载文件可传两边）
      printf '%s\n' "${TODO[@]:-}" "${FTODO[@]:-}" | sed '/^$/d' | sort -u > /tmp/all_todo.txt
      mapfile -t TODO < /tmp/all_todo.txt
    fi
  fi

  if [ "${#TODO[@]}" -eq 0 ]; then
    echo "$TAG: 资产已齐全，无需上传"
    MIRRORED=$((MIRRORED+1))
    continue
  fi
  echo "需下载/上传 ${#TODO[@]} 个: ${TODO[*]}"

  mkdir -p "$ASSET_DIR/$TAG"
  df -h "$ASSET_DIR" | tail -1
  # 并行下载缺失资产（3 并发；60 秒内速度 <10KB/s 视为停滞，断开重试；
  # 单个失败不炸全局，记入 failed.txt 二次重试；每文件完成后打进度行）
  jq -r --argjson names "$(printf '%s\n' "${TODO[@]}" | jq -R . | jq -s .)" \
    '.assets[] | select(.name as $n | $names | index($n)) | .browser_download_url' \
    "$UP_JSON" | xargs -P3 -I{} sh -c '
      f="$1/$(basename "$2")"
      if curl -fL --retry 5 --retry-delay 10 --retry-all-errors --connect-timeout 30 \
           --speed-limit 10240 --speed-time 60 \
           -o "$f" "$2" 2>>"$1/dl-errors.log"; then
        echo "  ⬇ $(du -m "$f" | cut -f1)MB  $(basename "$2")"
      else
        echo "$2" >> "$1/failed.txt"
      fi
    ' sh "$ASSET_DIR/$TAG"
  if [ -f "$ASSET_DIR/$TAG/failed.txt" ]; then
    echo "首轮失败 $(wc -l < "$ASSET_DIR/$TAG/failed.txt") 个，串行重试..."
    while read -r u; do
      curl -fL --retry 5 --retry-delay 10 --retry-all-errors --connect-timeout 30 \
           --speed-limit 10240 --speed-time 60 \
        -o "$ASSET_DIR/$TAG/$(basename "$u")" "$u" 2>>"$ASSET_DIR/$TAG/dl-errors.log" \
        || echo "仍失败: $u"
      sleep 2
    done < "$ASSET_DIR/$TAG/failed.txt"
    tail -5 "$ASSET_DIR/$TAG/dl-errors.log" 2>/dev/null || true
  fi

  # 上传已下载的资产（排除诊断文件；--clobber 允许覆盖同名未完成资产；fork-<tag> 存在则两边都传）
  UP_FILES=(find "$ASSET_DIR/$TAG" -maxdepth 1 -type f ! -name "dl-errors.log" ! -name "failed.txt")
  if $UP_FILES | grep -q .; then
    $UP_FILES -print0 | xargs -0 -r gh release upload "$TAG" --repo "$FORK" --clobber
    if [ -n "$FTAG" ]; then
      $UP_FILES -print0 | xargs -0 -r gh release upload "$FTAG" --repo "$FORK" --clobber
    fi
  fi

  # 上传核验：列出两边实际资产数
  UP_COUNT=${#UP_ASSETS[@]}
  GOT=$(gh release view "$TAG" --repo "$FORK" --json assets --jq '.assets | length')
  echo "✅ $TAG: fork 现有 $GOT/$UP_COUNT 个资产（缺的下次运行自动续补）"
  rm -rf "$ASSET_DIR/$TAG"   # 成功即清理，避免 runner 磁盘被多 release 累积撑爆
  MIRRORED=$((MIRRORED+1))
done

echo "本次共镜像 $MIRRORED 个 release"
