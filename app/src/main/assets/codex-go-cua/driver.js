// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Evaluated ONLY in AndroidX's isolated JS process. The host supplies no JS/native
// bindings. It validates each bounded action independently before dispatch.
((packageName, channel) => {
  "use strict"
  const parse = JSON.parse, stringify = JSON.stringify
  const define = (key, value) => Object.defineProperty(globalThis, key, { value })
  let turn = null
  let lastFrame = null
  const check = (ok, message) => { if (!ok) throw new Error(message) }
  const write = value => {
    const text = typeof value === "string" ? value : stringify(value) ?? String(value)
    check(turn && !turn.done, "No active evaluation")
    // Keep later explicit writes visible after a large accessibility snapshot.
    const output = turn.output + (turn.output ? "\n" : "") + text
    turn.output = output.length <= 16384 ? output : "…\n" + output.slice(-16382)
  }
  function request(action) {
    check(turn && !turn.done, "No active evaluation")
    check(!turn.pending, "Await each Android action in order")
    const wire = stringify(action)
    return new Promise(resolve => { turn.pending = { wire, resolve } })
  }
  const target = Object.freeze({ id: packageName, name: packageName, packageName, bundleId: packageName })
  const screenshot = () => request({ type: "screenshot" })
  async function state({ emit = true } = {}) {
    const result = await screenshot()
    if (emit) write(result.text)
    return result
  }
  function point(value, y) {
    return typeof value === "number" ? { x: value, y } : { x: value.x, y: value.y }
  }
  function click(type, value, y) {
    check(!value?.button || value.button === "left" || value.button === 0, "Only left clicks are supported")
    check(!value?.keys?.length && !value?.modifiers?.length, "Modified clicks are unsupported")
    return request({ type, ...point(value, y) })
  }
  function keypress(value) {
    const keys = value?.keys ?? value?.key ?? value
    return request({ type: "keypress", keys: Array.isArray(keys) ? keys : [keys] })
  }
  function waitForChange({ timeout_ms = 1500 } = {}) {
    check(Number.isInteger(timeout_ms) && timeout_ms > 0 && timeout_ms <= 3000, "timeout_ms must be 1–3000")
    return request({ type: "wait_for_change", timeout_ms })
  }
  const doubleClick = (value, y) => click("double_click", value, y)
  const actions = Object.freeze({
    getState: state, screenshot, getScreenshot: screenshot, get_screenshot: screenshot, waitForChange,
    click: (value, y) => click("click", value, y),
    doubleClick, double_click: doubleClick,
    type: value => request({ type: "type", text: typeof value === "string" ? value : value.text }),
    keypress, keyPress: keypress, pressKey: keypress,
    scroll: value => request({
      type: "scroll", ...point(value),
      scroll_x: value.scroll_x ?? value.scrollX ?? value.deltaX ?? 0,
      scroll_y: value.scroll_y ?? value.scrollY ?? value.deltaY ?? 0,
    }),
    drag: value => request({ type: "drag", path: value.path ?? value }),
    wait: value => request({ type: "wait", ms: typeof value === "object" ? value?.ms : value }),
  })
  const app = Object.freeze({ ...target, ...actions, cua: actions })
  define("cua", Object.freeze({
    async getState(options) {
      const frame = await state(options)
      return { ...frame, apps: [target], browsers: [] }
    },
    async getApp(name, options) {
      const id = typeof name === "string" ? name : name?.packageName ?? name?.bundleId ?? name?.id ?? name?.name
      check(id === packageName, "Only the shared Android package is available")
      await state(options)
      return app
    },
  }))
  define("nodeRepl", Object.freeze({
    write,
    async emitImage(frame) {
      // Only the Android host can send actual pixels. It attaches the last frame.
      check(frame && frame === lastFrame && frame === turn?.frame, "Use the latest screenshot from this call")
    },
  }))

  // Indirect eval starts in the isolate's global scope, outside this closure.
  // The returned strict function closes over each successful cell's lexical
  // variables, so let/const, functions and await survive across evaluations.
  let run = source => (0, eval)(source)
  async function execute(cell, code) {
    try {
      const next = await run('(async () => { "use strict";\n' + code +
        '\n;return function () { return eval(arguments[0]) }\n})()')
      if (typeof next === "function") run = next
      else if (next !== undefined) write(next)
      if (cell.pending) cell.error = "Await every Android action"
    } catch (error) {
      cell.error = String(error).slice(0, 800) || "JavaScript failed"
    } finally {
      cell.done = true
    }
  }
  define("__androidCua", (key, op, data) => {
    check(key === channel, "Invalid channel")
    if (op === "start") {
      check(!turn, "Busy")
      turn = { done: false, output: "", frame: null }
      execute(turn, data)
    } else if (op === "reply") {
      check(turn.pending?.sent && !turn.done, "Unexpected response")
      const { resolve } = turn.pending
      turn.pending = null
      lastFrame = turn.frame = Object.freeze({ ...target, ...parse(data) })
      resolve(lastFrame)
    } else if (op === "poll") {
      if (turn.done) {
        const result = turn.error ? "!" + turn.error : "=" + turn.output
        turn = lastFrame = null
        return result
      }
      if (turn.pending && !turn.pending.sent) {
        turn.pending.sent = true
        return ">" + turn.pending.wire
      }
    }
    return ""
  })
  return "ready"
})
