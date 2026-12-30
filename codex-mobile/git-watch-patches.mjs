// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {createHash} from "node:crypto";

// Both supported desktop builds have the same worker after the IPC encoding pass.
const digest = "088cfe651b23e9ce2753845aa7b6f00e26b0361b01368d6d6a6aaed785cb04c8";
const edits = [
  // Desktop expands Git config sources into a watch on every ancestor, including
  // /data and /data/user. Android grants traversal, not directory watches there.
  ['getWatchTargets:mX,',
   'getWatchTargets:"linux"===process.platform?require("@parcel/watcher").gitConfigTargets:mX,'],
  // Mark only config-only watches. Keep shared Git metadata, refs and the
  // recursive worktree on their normal paths, including native error recovery.
  ['path:e.watchPath,recursive:e.recursive,renameEventHandling:',
   'path:e.watchPath,recursive:e.recursive,...(!e.recursive&&this.options.host.isLocal&&"linux"===process.platform&&e.handlers.length===1&&this.ignoreSourceWatches.has(e.watchPath)?{mobileGitConfig:true}:{}),renameEventHandling:'],
  ['startMetadataWatch:(e,t)=>e.isLocal?',
   'startMetadataWatch:(e,t)=>e.isLocal&&t.mobileGitConfig?require("@parcel/watcher").watchGitConfig(t):e.isLocal?'],
];

export function patchGitWatch(file, source) {
  if (file !== "worker.js" && !file.endsWith("/worker.js")) return source;
  const original = edits.reduce((s, [before, after]) => s.replace(after, () => before), source);
  if (createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected desktop Git worker");
  const patched = edits.reduce((s, [before, after]) => {
    if (s.split(before).length !== 2) throw Error("Ambiguous Git watch hook");
    return s.replace(before, () => after);
  }, original);
  if (source !== original && source !== patched) throw Error("Partial Git watch adapter");
  return patched;
}
