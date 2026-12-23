// Targeted patches for the pinned desktop runtime used inside the phone shell.
// Keep this separate from the web-pack edits so the mobile package can be
// reproduced and the exact source guard stays visible in tests.
import {createHash} from "node:crypto";

const titleFile = "app-server-host-816-2264cb0fd84206d7.js";
const streamFile = "app-server-host.js";
const titleDigest = "8abd64aad9352635432194118c62ef146c9cd26990dba28df257209ef5e8fb13";
const streamDigest = "8cbd50709c3317689d615476772f2d31742f39a861bc28494ed4f1c425aed882";

// Accept exactly the pinned mobile source or its complete, byte-identical
// upgrade. Never mix a new bootstrap with a partially applied old patch.
function applyPinned(source, digest, edits) {
  const original = edits.reduce((s, [before, after]) => s.replace(after, () => before), source);
  if (createHash("sha256").update(original).digest("hex") !== digest)
    throw Error("Unexpected mobile bootstrap digest");
  const result = edits.reduce((s, [before, after]) => {
    if (s.split(before).length !== 2) throw Error("Unexpected mobile bootstrap marker");
    return s.replace(before, () => after);
  }, original);
  if (source !== original && source !== result) throw Error("Partial mobile bootstrap patch");
  return result;
}

/**
 * Defer automatic title generation until the first turn has been admitted.
 *
 * The stock startup path invokes onFirstTurnReady before executeTurnStart.
 * That callback sends a second Responses request for the title, which can
 * occupy the CLI's single local lane and delay the user's first observable
 * output. The callback remains intact and is still guarded by the original
 * error handling. Running it in finally preserves the title fallback even
 * when the first turn is rejected or fails.
 */
export function deferInitialTitle(source) {
  const before =
    'i=S??g,null!=i?Promise.resolve().then(async()=>{await i({conversationId:ei,cwd:eo??null,prewarm:eu})}).catch(t=>{e.logger.warning("First turn ready callback failed",{safe:{},sensitive:{error:t}})}):t.runtimeSettings.onFirstTurnReady?.({conversationId:ei,cwd:eo??null,startParams:r});let f=w.flatMap';
  const after =
    'i=S??g;try{let f=w.flatMap';
  const tail = 'x??m);return{status:"accepted",turnId:I.turn.id}}catch(e){';
  const deferredTail =
    'x??m);return{status:"accepted",turnId:I.turn.id}}finally{Promise.resolve().then(()=>null!=i?i({conversationId:ei,cwd:eo??null,prewarm:eu}):t.runtimeSettings.onFirstTurnReady?.({conversationId:ei,cwd:eo??null,startParams:r})).catch(t=>{e.logger.warning("First turn ready callback failed",{safe:{},sensitive:{error:t}})})}}catch(e){';
  return applyPinned(source, titleDigest, [[before, after], [tail, deferredTail]]);
}

// Coalesce only adjacent plain text notifications within the existing
// synchronous drain (normally at most 8ms/200 lines). No timer, stream reader
// or extra queue. The first delta of each run takes the original route.
export const burstProcessorSource = String.raw`function mobileProcessor(Processor, owner, options) {
  if (owner.options.transport.kind !== "stdio") return new Processor(options);
  let previous, pending, connection;
  function reset() {
    previous = pending = connection = undefined;
  }
  function flush() {
    const batch = pending, active = connection;
    reset();
    if (batch && active === owner.connection && owner.initialized)
      options.onMessage(batch.message, batch.bytes, batch.timing);
  }
  function nonempty(value) {
    return typeof value === "string" && value.length > 0;
  }
  function onMessage(message, bytes, timing) {
    const params = message?.params;
    if (!owner.initialized || !owner.connection ||
        message?.method !== "item/agentMessage/delta" || Object.keys(message).length !== 2 ||
        !nonempty(params?.delta) || !nonempty(params.itemId) || !nonempty(params.threadId) ||
        !nonempty(params.turnId) || Object.keys(params).length !== 4 ||
        !Number.isSafeInteger(bytes) || bytes <= 0 || bytes > 16384) {
      flush();
      return options.onMessage(message, bytes, timing);
    }
    if (connection !== owner.connection || previous?.threadId !== params.threadId ||
        previous.turnId !== params.turnId || previous.itemId !== params.itemId ||
        (pending && pending.bytes + bytes > 16384)) {
      flush();
      previous = params;
      connection = owner.connection;
      return options.onMessage(message, bytes, timing);
    }
    if (pending) {
      pending.message.params.delta += params.delta;
      pending.bytes += bytes;
    } else {
      pending = {message: {...message, params: {...params}}, bytes, timing};
    }
    return {routeKind: "notification", method: message.method};
  }
  return new class extends Processor {
    drainLineQueue(all) {
      flush();
      try { return super.drainLineQueue(all); }
      finally { flush(); }
    }
    reset() { reset(); return super.reset(); }
    setPaused(value) { if (value) flush(); return super.setPaused(value); }
  }({...options, onMessage});
}`;

export function patchMobileBootstrap(file, source) {
  const name = file.split("/").pop();
  if (name === titleFile) return deferInitialTitle(source);
  if (name !== streamFile) throw Error("Unknown mobile bootstrap " + name);
  return applyPinned(source, streamDigest, [[
    "this.incomingLineProcessor=new cV.d({logger:this.logger,decodePayload:pf,",
    "this.incomingLineProcessor=(" + burstProcessorSource + ")(cV.d,this,{logger:this.logger,decodePayload:pf,",
  ]]);
}

export const mobileBootstraps = [titleFile, streamFile];
