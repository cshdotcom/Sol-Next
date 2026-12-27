#!/usr/bin/env bash
# 源码一致性比对（由 .github/workflows/sync-upstream.yml 的 source-divergence job 调用）：
#   比较 fork main 与上游 main 的源码差异（排除 fork 自有的 CI 基建文件）：
#   1) 一致 → 什么都不做（mirror-release 会用官方同名 tag 完整复制上游发行）
#   2) 有差异 →
#      a. 把 fork main 推送到专门分支 fork-mods（只增不减：分支始终保存 fork 全量源码）
#      b. 按最新上游 tag 生成 fork-<tag> 的 tag（指向 fork-mods 当前 commit）并创建 Release：
#         - Release 自带 fork 源码归档（Source code zip/tar.gz，GitHub 自动生成）
#         - 附 DIFF_REPORT.txt（差异文件明细 + fork 独有提交清单）
#         - 正文说明差异概况；上游资产由后续 mirror-release job 一并补传到本 Release
# 边界：只读上游公开 API/git fetch；只写本 fork 的 fork-mods 分支与 Release。
set -euo pipefail

UPSTREAM="${UPSTREAM:-chongyangzhang92-hub/codex-go}"
FORK="${FORK:-cshdotcom/Sol-Next}"
BRANCH="fork-mods"
# fork 自有 CI 基建：不算“源码差异”（否则永远判不等）
EXCLUDE=(
  ':(exclude).github/**'
  ':(exclude)scripts/ota-release.sh'
  ':(exclude)scripts/mirror-release.sh'
  ':(exclude)scripts/source-divergence.sh'
)

echo "== 拉取上游 main =="
git fetch --force "https://github.com/$UPSTREAM.git" main
UP_SHA="$(git rev-parse FETCH_HEAD)"
HEAD_SHA="$(git rev-parse HEAD)"
echo "上游 main: $UP_SHA"
echo "fork main: $HEAD_SHA"

if git diff --quiet "$UP_SHA" "$HEAD_SHA" -- . "${EXCLUDE[@]}"; then
  echo "✅ fork 源码与上游一致（排除 CI 基建后），无需 fork-mods 分支/发行"
  exit 0
fi

DIFF_STAT="$(git diff --stat "$UP_SHA" "$HEAD_SHA" -- . "${EXCLUDE[@]}" | tail -1)"
DIFF_FILES="$(git diff --name-status "$UP_SHA" "$HEAD_SHA" -- . "${EXCLUDE[@]}")"
# fork 独有提交（不在上游历史中的）
FORK_ONLY_COMMITS="$(git log --oneline "$UP_SHA".."$HEAD_SHA" -- . "${EXCLUDE[@]}" | head -20 || true)"
echo "⚠️ 检测到源码差异: $DIFF_STAT"

echo "== 推送分支 $BRANCH（保存 fork 全量源码）=="
git push --force-with-lease origin "HEAD:refs/heads/$BRANCH"

echo "== 按最新上游 tag 创建 fork-<tag> Release =="
TAG="$(gh api "repos/$UPSTREAM/releases/latest" --jq .tag_name)"
FTAG="fork-$TAG"
echo "上游最新 release tag: $TAG → fork tag: $FTAG"

REPORT="$(mktemp)"
{
  echo "# 源码差异报告：fork main vs 上游 $UP_SHA"
  echo
  echo "汇总: $DIFF_STAT"
  echo
  echo "## 差异文件"
  echo '```'
  echo "$DIFF_FILES"
  echo '```'
  echo
  echo "## fork 独有提交（前 20）"
  echo '```'
  echo "${FORK_ONLY_COMMITS:-（无）}"
  echo '```'
} > "$REPORT"

if gh release view "$FTAG" --repo "$FORK" >/dev/null 2>&1; then
  echo "Release $FTAG 已存在 → 只更新差异报告"
  gh release upload "$FTAG" "$REPORT#DIFF_REPORT.txt" --repo "$FORK" --clobber
else
  NOTES="$(mktemp)"
  {
    echo "🛠 fork 源码相对上游 [$UPSTREAM@$TAG](https://github.com/$UPSTREAM/releases/tag/$TAG) 存在差异：$DIFF_STAT"
    echo
    echo "- 本 Release 基于专门分支 [\`$BRANCH\`](https://github.com/$FORK/tree/$BRANCH)（commit \`$HEAD_SHA\`），源码归档见下方 Source code (zip/tar.gz)"
    echo "- 差异明细见附件 \`DIFF_REPORT.txt\`"
    echo "- 上游全部发行资产已由镜像流程补传到本 Release（与上游同名 tag Release 内容一致，一个不落）"
  } > "$NOTES"
  gh release create "$FTAG" --repo "$FORK" --target "$HEAD_SHA" \
    --title "fork build for $TAG (source diverged)" --notes-file "$NOTES"
  gh release upload "$FTAG" "$REPORT#DIFF_REPORT.txt" --repo "$FORK" --clobber
fi
echo "✅ fork-mods 分支与 $FTAG Release 就绪（上游资产由 mirror-release 补传）"
