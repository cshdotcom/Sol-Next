// A local Responses fixture drives the CLI. Android instrumentation supplies a private
// working directory, the CLI, its plugin cache and the real Kotlin MCP transport.
import { spawn } from "node:child_process"
import { createInterface } from "node:readline"

import { createHash } from "node:crypto"

const imageHash = process.env.TEST_CUA_IMAGE_SHA
const server = "android_computer_use"
const plugin = "android-computer-use@codex-go-android"
const namespace = "mcp__" + server
const calls = [
  { name: "status", arguments: {} },
  { name: "computer", arguments: { actions: [{ type: "screenshot" }] } },
]
const callId = index => "call_cua_" + index
let provider, cli, timeout, threadId
let requests = 0
const completed = []
const pending = new Map()
let finish, fail
const outcome = new Promise((resolve, reject) => {
  finish = resolve
  fail = reject
})

// Keep all diagnostics fixed. CLI errors, tool payloads and process arguments may be private.
class ProbeFailure extends Error {}
function check(ok, reason) {
  if (!ok) throw new ProbeFailure(reason)
}

function checkPayload(value, index, fromModel = false) {
  if (index === 1 && imageHash) {
    const images = fromModel ? value?.filter(part => part.type === "input_image")
      : value[0]?.content?.filter(part => part.type === "image")
    check(images?.length === 1, fromModel ? "missing model image" : "missing CLI image")
    const image = images[0]
    const url = fromModel ? image.image_url : "data:" + image.mimeType + ";base64," + image.data
    check(url?.startsWith("data:image/jpeg;base64,"), "JPEG type")
    const hash = createHash("sha256").update(Buffer.from(url.split(",")[1], "base64")).digest("base64")
    check(hash === imageHash, fromModel ? "model JPEG changed" : "CLI JPEG changed")
    return
  }
  const text = JSON.stringify(value) || ""
  check(!/data:image\/|"type":"(?:input_|output_)?image"|"image_url":/.test(text), "unexpected image")
  if (index === 0) {
    check(/android/i.test(text) && text.includes("authorized=" + Boolean(imageHash)), "bad authorization status")
  } else {
    if (!text.includes("没有正在共享")) {
      const cause = /需要当前聊天/.test(text) ? "metadata" :
        /工具或参数|工具参数/.test(text) ? "arguments" :
        /approval|sandbox|拒绝|policy|denied|not allowed|not permitted|rejected/i.test(text) ? "policy" :
        /timed out|closed|transport|connect/i.test(text) ? "transport" : "unknown"
      throw new ProbeFailure("missing no-share error " + cause + " chars=" + text.length)
    }
  }
}

function scriptedResponse(body) {
  const round = requests++
  check(round <= calls.length, "unexpected model request")
  if (round === 0) {
    const group = body.tools.find(t => t.type === "namespace" && t.name === namespace)
    const names = group?.tools.filter(t => t.type === "function").map(t => t.name) || []
    check(["computer", "status", "stop"].every(n => names.includes(n)), "plugin tools missing")
  } else {
    const output = body.input.find(t => t.type === "function_call_output" && t.call_id === callId(round - 1))
    checkPayload(output?.output, round - 1, true)
  }
  const step = calls[round]
  const item = step ? {
    type: "function_call", id: "fc_cua_" + round, call_id: callId(round),
    namespace, name: step.name, arguments: JSON.stringify(step.arguments), status: "completed",
  } : {
    type: "message", id: "msg_cua", role: "assistant", status: "completed",
    content: [{ type: "output_text", text: "Done", annotations: [] }],
  }
  const response = { id: "resp_cua_" + round, object: "response" }
  const events = [
    { type: "response.created", response: { ...response, status: "in_progress", output: [] } },
    { type: "response.output_item.added", output_index: 0, item: { ...item, status: "in_progress" } },
    { type: "response.output_item.done", output_index: 0, item },
    { type: "response.completed", response: { ...response, status: "completed", output: [item] } },
  ]
  const stream = events.map(e => "event: " + e.type + "\ndata: " + JSON.stringify(e) + "\n\n").join("")
  return new Response(stream, { headers: { "Content-Type": "text/event-stream" } })
}

function receive({ method, id, result, error, params }) {
  if (!method && pending.has(id)) {
    const request = pending.get(id)
    pending.delete(id)
    check(!error, "RPC " + request.method)
    request.resolve(result)
    return
  }
  if (method === "item/completed" && params.item?.type === "mcpToolCall") {
    const item = params.item
    const index = completed.length
    check(params.threadId === threadId && item.server === server && item.pluginId === plugin, "wrong plugin or thread")
    check(item.id === callId(index) && item.tool === calls[index]?.name, "unexpected tool call")
    check(index === 0 || imageHash ? item.status === "completed" : item.status === "failed", "wrong tool status")
    checkPayload([item.result, item.error], index)
    completed.push(item.tool)
  }
  if (method === "turn/completed") {
    check(params.threadId === threadId && params.turn.status === "completed", "turn failed")
    check(requests === 3 && completed.length === 2, "incomplete tool loop")
    finish()
  }
}

async function run() {
  provider = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    async fetch(req) {
      if (req.method !== "POST" || new URL(req.url).pathname !== "/v1/responses") {
        return new Response(null, { status: 404 })
      }
      try {
        return scriptedResponse(await req.json())
      } catch (error) {
        fail(error)
        return new Response(null, { status: 400 })
      }
    },
  })
  const config = [
    "analytics.enabled=false", "check_for_update_on_startup=false",
    'model_provider="fixture"', 'model="gpt-5.4"',
    'model_providers.fixture.name="fixture"', 'model_providers.fixture.wire_api="responses"',
    'model_providers.fixture.base_url="http://127.0.0.1:' + provider.port + '/v1"',
    "model_providers.fixture.requires_openai_auth=false",
    "model_providers.fixture.request_max_retries=0", "model_providers.fixture.stream_max_retries=0",
  ]
  cli = spawn("codex", [
    "app-server", ...config.flatMap(value => ["-c", value]), ...JSON.parse(process.env.TEST_CUA_ARGS),
  ], { stdio: ["pipe", "pipe", "ignore"] })
  cli.once("error", () => fail(new ProbeFailure("CLI launch")))
  cli.once("exit", () => fail(new ProbeFailure("CLI exited")))
  cli.stdin.on("error", () => fail(new ProbeFailure("CLI pipe")))
  createInterface({ input: cli.stdout }).on("line", line => {
    try { receive(JSON.parse(line)) } catch (error) { fail(error) }
  })
  let seq = 0
  const send = message => cli.stdin.write(JSON.stringify(message) + "\n")
  const rpc = (method, params) => new Promise(resolve => {
    const id = ++seq
    pending.set(id, { resolve, method })
    send({ method, params, id })
  })
  await rpc("initialize", {
    clientInfo: { name: "android_cua_test", version: "1.0.0" }, capabilities: { experimentalApi: true },
  })
  send({ method: "initialized" })
  const start = await rpc("thread/start", {
    // Use the normal chat defaults passed in by webOverrides. A forced read-only
    // CLI sandbox rejects non-read-only MCP calls before Android can check the grant.
    cwd: process.cwd(), ephemeral: true,
  })
  threadId = start.thread?.id
  check(threadId, "missing thread")
  await rpc("turn/start", {
    threadId, input: [{ type: "text", text: imageHash ? "Check the synthetic JPEG transport fixture." : "Check Android status, then verify screenshot denial without screen sharing." }],
  })
}

try {
  timeout = setTimeout(() => fail(new ProbeFailure("timeout")), 30000)
  run().catch(fail)
  await outcome
  console.log("CUA_PROBE_OK")
} catch (error) {
  console.error("CUA_PROBE_FAILED " + (error instanceof ProbeFailure ? error.message : "protocol"))
  process.exitCode = 1
} finally {
  clearTimeout(timeout)
  provider?.stop(true)
  cli?.stdin?.end()
  cli?.kill()
}
