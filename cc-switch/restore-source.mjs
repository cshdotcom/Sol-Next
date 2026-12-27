#!/usr/bin/env node
// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Materialize the source without a network request or changes to the Git index.
import { execFileSync } from 'node:child_process'
import { createHash } from 'node:crypto'
import {
  lstatSync, mkdirSync, mkdtempSync, readdirSync, readFileSync, realpathSync, renameSync, rmSync,
} from 'node:fs'
import { dirname, join, resolve } from 'node:path'

const here = import.meta.dirname

function verified(name, sha256) {
  const data = readFileSync(join(here, name))
  if (createHash('sha256').update(data).digest('hex') !== sha256) {
    throw new Error('SHA-256 mismatch for ' + name)
  }
  return data
}

function restore(target) {
  const existing = lstatSync(target, { throwIfNoEntry: false })
  if (existing && (!existing.isDirectory() || readdirSync(target).length !== 0)) {
    throw new Error('Choose a new or empty directory. Leaving untouched ' + target)
  }
  const archive = verified('cc-switch-4.0.63.tar.gz',
    '0ee7b828112d76bd446d7882a2fbd8412a853c9e21ef070a10454c0f32ae77c8')
  const patch = verified('android-overlay.patch',
    'ee5a1036ebd1c814462e9d8668af5caa5d1835d3e8b0aae392250ae9e3eef1c2')
  mkdirSync(dirname(target), { recursive: true })
  const parent = realpathSync(dirname(target))
  const stage = mkdtempSync(join(parent, '.restore-'))
  try {
    execFileSync('tar', ['-xzf', '-', '--strip-components=1'], { cwd: stage, input: archive })
    if (!readFileSync(join(stage, 'LICENSE')).equals(readFileSync(join(here, 'LICENSE')))) {
      throw new Error('The bundled license differs from the original')
    }
    // Keep git apply rooted at the extracted tree even inside another checkout.
    const env = { ...process.env, GIT_CEILING_DIRECTORIES: parent }
    delete env.GIT_DIR
    delete env.GIT_WORK_TREE
    delete env.GIT_INDEX_FILE
    execFileSync('git', ['apply', '--no-index', '--whitespace=error'], { cwd: stage, env, input: patch })
    if (!lstatSync(join(stage, 'src-tauri/src/tray_mobile.rs')).isFile()) {
      throw new Error('Missing Android compatibility module')
    }
    // POSIX rename refuses a destination that became nonempty during extraction.
    renameSync(stage, target)
  } finally {
    rmSync(stage, { recursive: true, force: true })
  }
  console.log('Restored CC Switch 4.0.63 with Android changes in ' + target)
}

try {
  const args = process.argv.slice(2)
  if (args.length > 1 || args[0] === '' || args[0]?.startsWith('-')) {
    throw new Error('Usage: node cc-switch/restore-source.mjs [new-or-empty-directory]')
  }
  restore(args.length ? resolve(args[0]) : join(here, 'upstream'))
} catch (error) {
  console.error(error.message)
  process.exitCode = 1
}
