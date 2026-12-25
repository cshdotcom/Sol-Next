import { createServer } from 'node:http';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { integer, limits, RelayError, reject } from './limits.mjs';
import { pcmWav, textUnits } from './wav.mjs';

const API='https://api.deepseek.com/v1/tools/';
const MiB=1024*1024;
const ASR_MAX=8*MiB;
const TTS_JSON_MAX=65536;
const ME_MAX=65536;
const ASR_JSON_MAX=262144;
const json=(res,status,value)=>{
  res.writeHead(status,{'Content-Type':'application/json; charset=utf-8'});
  res.end(JSON.stringify(value));
};
const mediaType=s=>String(s||'').split(';')[0].trim().toLowerCase();
function authEndpoint(s){
  try{
    const u=new URL(s);
    if(u.protocol==='https:'&&!u.username&&!u.password&&!u.search&&!u.hash&&u.pathname.endsWith('/me'))return u.href;
  }catch{}
  return null;
}
async function read(stream,max,remote=false){
  const chunks=[];
  let n=0;
  if(!stream)reject(502,'bad_provider_response');
  const input=remote?stream:stream.iterator({destroyOnReturn:false});
  for await(const chunk of input){
    n+=chunk.length;
    if(n>max)reject(remote?502:413,remote?'bad_provider_response':'too_large');
    chunks.push(chunk);
  }
  return Buffer.concat(chunks,n);
}
function parse(bytes,remote=true){
  try{
    const value=JSON.parse(new TextDecoder('utf8',{fatal:true}).decode(bytes));
    if(value&&typeof value==='object'&&!Array.isArray(value))return value;
  }catch{}
  reject(remote?502:400,remote?'bad_provider_response':'invalid_body');
}
async function remoteBytes(response,accepted,max){
  const type=mediaType(response.headers.get('content-type'));
  if(!response.ok||!accepted.includes(type)||Number(response.headers.get('content-length'))>max){
    await response.body?.cancel().catch(()=>{});
    reject(502,'bad_provider_response');
  }
  return read(response.body,max,true);
}
export function createRelay({env=process.env,fetcher=globalThis.fetch}={}){
  const key=env.VOICE_DEEPSEEK_API_KEY;
  const me=authEndpoint(env.SOL_AUTH_ME_URL);
  const voice=env.VOICE_DEEPSEEK_SPEAKER||'stella';
  const ready=Boolean(me&&key&&/^[\x21-\x7e]{1,512}$/.test(key)&&['stella','tide'].includes(voice));
  const maxAudio=integer(env.VOICE_MAX_OUTPUT_BYTES,16*MiB,96*MiB);
  const timeout=integer(env.VOICE_TIMEOUT_MS,60000,180000);
  const meter=ready?limits(env):null;
  async function validate(req,signal){
    const bearer=req.headers.authorization;
    if(!bearer||!/^Bearer sol_sess_[A-Za-z0-9._~-]{15,2040}$/.test(bearer))reject(401,'sign_in_required');
    let response;
    try {
      response=await fetcher(me,{
        method:'GET',redirect:'error',
        headers:{accept:'application/json',authorization:bearer},
        signal:AbortSignal.any([signal,AbortSignal.timeout(5000)])
      });
    }catch{reject(503,'auth_unavailable')}
    if(response.status===401||response.status===403){
      await response.body?.cancel().catch(()=>{});
      reject(401,'sign_in_required');
    }
    let auth;
    try{auth=parse(await remoteBytes(response,['application/json'],ME_MAX))}
    catch{reject(503,'auth_unavailable')}
    if((auth.ok!==undefined&&auth.ok!==true)||typeof auth.uid!=='string'||!auth.uid.trim()||auth.uid.length>256)reject(401,'sign_in_required');
    return meter.identity(auth.uid.trim());
  }
  async function provider(path,options,signal){
    const response=await fetcher(API+path,{
      method:'POST',redirect:'error',
      ...options,
      headers:{...options.headers,authorization:'Bearer '+key},
      signal:AbortSignal.any([signal,AbortSignal.timeout(timeout)])
    });
    if(!response.ok){
      await response.body?.cancel().catch(()=>{});
      if(response.status===429||response.status===503)reject(503,'provider_busy');
      if([401,402,403].includes(response.status))reject(503,'provider_unavailable');
      if([408,504].includes(response.status))reject(504,'timeout');
      if(response.status===400||response.status===422)reject(422,'unsupported_input');
      reject(502,'provider_unavailable');
    }
    return response;
  }
  async function route(req,res){
    if(req.method==='GET'&&req.url==='/v1/voice/status')return json(res,200,{available:ready});
    const kind=req.url==='/v1/voice/asr'?'asr':req.url==='/v1/voice/tts'?'tts':null;
    if(!kind||req.method!=='POST')reject(404,'not_found');
    if(!ready)reject(503,'not_configured');
    const max=kind==='asr'?ASR_MAX:TTS_JSON_MAX;
    if(req.headers['content-encoding']||mediaType(req.headers['content-type'])!==(kind==='asr'?'audio/wav':'application/json'))reject(415,'invalid_media');
    if(Number(req.headers['content-length'])>max)reject(413,'too_large');
    const controller=new AbortController();
    res.once('close',()=>controller.abort());
    const signal=controller.signal;
    meter.begin();
    let activeUser;
    try{
      const id=await validate(req,signal);
      meter.enter(id);
      activeUser=id;
      const bytes=await read(req,max);
      signal.throwIfAborted();
      if(kind==='asr'){
        const {wav,seconds}=pcmWav(bytes);
        meter.charge(id,'asr',seconds);
        const body=new FormData();
        body.append('file',new Blob([wav],{type:'audio/wav'}),'speech.wav');
        const response=await provider('asr',{body},signal);
        const obj=parse(await remoteBytes(response,['application/json'],ASR_JSON_MAX));
        if(typeof obj.text!=='string'||Buffer.byteLength(obj.text)>65536)reject(502,'bad_provider_response');
        return json(res,200,{text:obj.text});
      }
      const obj=parse(bytes,false);
      if(Object.keys(obj).length!==1||typeof obj.text!=='string'||!obj.text.trim()||!obj.text.isWellFormed()||obj.text.includes('\0'))reject(400,'invalid_text');
      const units=textUnits(obj.text);
      if(units>10000)reject(413,'too_long');
      meter.charge(id,'tts',units);
      const response=await provider('tts',{
        headers:{'content-type':'application/json'},
        body:JSON.stringify({text:obj.text,voice_id:voice,format:'wav',filter_markdown:true})
      },signal);
      const data=await remoteBytes(response,['audio/wav','audio/x-wav','application/octet-stream'],maxAudio);
      const {wav}=pcmWav(data,true);
      if(wav.length>maxAudio)reject(502,'bad_provider_response');
      res.writeHead(200,{'Content-Type':'audio/wav','Content-Length':wav.length});
      res.end(wav);
    }finally{meter.end(activeUser)}
  }
  const server=createServer({maxHeaderSize:8192,headersTimeout:10000,requestTimeout:30000},(req,res)=>{
    res.setHeader('Cache-Control','no-store');
    res.setHeader('X-Content-Type-Options','nosniff');
    route(req,res).catch(error=>{
      if(res.destroyed||res.headersSent)return;
      // Drain without retaining rejected uploads. Closing mid-write can reset
      // the client connection before it receives the HTTP error response.
      if(!req.complete)req.resume();
      const status=error instanceof RelayError?error.status:error.name==='TimeoutError'?504:502;
      if(status===429)res.setHeader('Retry-After',error.code==='daily_limit'?Math.ceil((86400000-Date.now()%86400000)/1000):60);
      json(res,status,{error:error instanceof RelayError?error.code:status===504?'timeout':'service_unavailable'});
    });
  });
  server.once('close',()=>meter?.close());
  return server;
}
if(process.argv[1]&&resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  process.umask(0o077);
  const port=integer(process.env.VOICE_PORT,41742,65535);
  // systemd supplies the service-owned credential as a private read-only file.
  const dir=process.env.CREDENTIALS_DIRECTORY;
  const env=dir?{...process.env,VOICE_DEEPSEEK_API_KEY:readFileSync(resolve(dir,'deepseek'),'utf8').trim()}:process.env;
  const server=createRelay({env});
  server.listen(port,'127.0.0.1',()=>console.log('Voice relay listening on loopback port '+port));
  for(const sig of ['SIGINT','SIGTERM'])process.once(sig,()=>server.close());
}
