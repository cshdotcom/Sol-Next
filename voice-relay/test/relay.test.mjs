import { test } from 'node:test';
import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { once } from 'node:events';
import { mkdtemp, rm, readdir, readFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { createRelay } from '../server.mjs';

const authURL='https://accounts.invalid/v1/auth/me';
const providerURL='https://api.deepseek.com/v1/tools/';
const key=randomUUID();
const userA='Bearer sol_sess_'+randomUUID();
const userB='Bearer sol_sess_'+randomUUID();
const uid='mock-account-'+randomUUID();
// Blank PCM frames only. No captured voice, speech synthesis or real API requests.
function wav(frames=16000){
  const buf=Buffer.alloc(44+frames*2);
  buf.write('RIFF');buf.writeUInt32LE(buf.length-8,4);buf.write('WAVEfmt ',8);
  buf.writeUInt32LE(16,16);buf.writeUInt16LE(1,20);buf.writeUInt16LE(1,22);
  buf.writeUInt32LE(16000,24);buf.writeUInt32LE(32000,28);buf.writeUInt16LE(2,32);buf.writeUInt16LE(16,34);
  buf.write('data',36);buf.writeUInt32LE(frames*2,40);
  return buf;
}
function sound(data=wav()){return new Response(data,{headers:{'content-type':'audio/wav'}})}
async function fixture(t,overrides={},hooks={}){
  const dir=await mkdtemp(join(tmpdir(),'relay-'));
  const env={VOICE_STATE_DIR:dir,SOL_AUTH_ME_URL:authURL,VOICE_DEEPSEEK_API_KEY:key,...overrides};
  const checks=[],provider=[];
  async function fetcher(url,req){
    assert.equal(req.redirect,'error');
    if(url===authURL){
      checks.push(req);
      if(hooks.auth)return hooks.auth(req);
      return Response.json({ok:true,uid:req.headers.authorization===userA?uid:'other'});
    }
    provider.push({url,req});
    if(hooks.provider)return hooks.provider(url,req);
    if(url===providerURL+'asr')return Response.json({text:'mock response',extra:'private'});
    if(url===providerURL+'tts')return sound();
    throw Error('unexpected mocked endpoint');
  }
  let server,base;
  async function start(){
    server=createRelay({env,fetcher});
    server.listen(0,'127.0.0.1');
    await once(server,'listening');
    base='http://127.0.0.1:'+server.address().port+'/v1/voice/';
  }
  async function stop(){
    if(server.listening){
      server.close();
      await once(server,'close');
    }
  }
  await start();
  t.after(async()=>{await stop();await rm(dir,{recursive:true,force:true})});
  async function call(endpoint,body,token=userA){
    if(endpoint==='status')return fetch(base+endpoint);
    return fetch(base+endpoint,{
      method:'POST',headers:{authorization:token,'content-type':endpoint==='asr'?'audio/wav':'application/json'},
      body:Buffer.isBuffer(body)?body:JSON.stringify(body)
    });
  }
  return {dir,call,checks,provider,restart:async()=>{await stop();await start()}};
}

test('unconfigured, wrong URL or absent key keeps all POST calls closed',async t=>{
  for(const option of [{VOICE_DEEPSEEK_API_KEY:''},{VOICE_DEEPSEEK_SPEAKER:'invalid'},{SOL_AUTH_ME_URL:''},{SOL_AUTH_ME_URL:'http://accounts.invalid/me'}]){
    const f=await fixture(t,option);
    assert.deepEqual(await (await f.call('status')).json(),{available:false});
    assert.equal((await f.call('asr',wav())).status,503);
    assert.equal((await f.call('tts',{text:'test'})).status,503);
    assert.equal(f.checks.length+f.provider.length,0);
  }
});
test('bearer check is separate from ASR multipart and TTS JSON requests',async t=>{
  const f=await fixture(t);
  assert.deepEqual(await (await f.call('status')).json(),{available:true});
  assert.deepEqual(await (await f.call('asr',wav())).json(),{text:'mock response'});
  const input='temporary text '+randomUUID();
  const tts=await f.call('tts',{text:input});
  assert.equal(tts.headers.get('content-type'),'audio/wav');
  assert.deepEqual(Buffer.from(await tts.arrayBuffer()),wav());
  assert.equal(f.checks.length,2);
  for(const req of f.checks){
    assert.equal(req.method,'GET');assert.equal(req.body,undefined);
    assert.equal(req.headers.authorization,userA);
  }
  for(const {req} of f.provider){
    assert.equal(req.headers.authorization,'Bearer '+key);
    assert.equal(req.method,'POST');
  }
  const form=f.provider[0].req.body;
  assert.equal(f.provider[0].url,providerURL+'asr');
  assert.deepEqual([...form.keys()],['file']);
  assert.equal(form.get('file').type,'audio/wav');
  assert.deepEqual(Buffer.from(await form.get('file').arrayBuffer()),wav());
  assert.equal(f.provider[1].url,providerURL+'tts');
  assert.deepEqual(JSON.parse(f.provider[1].req.body),{text:input,voice_id:'stella',format:'wav',filter_markdown:true});
  await f.restart();
  for(const name of await readdir(f.dir)){
    const data=await readFile(join(f.dir,name));
    for(const value of [input,userA,uid,key])assert.equal(data.includes(value),false);
  }
});
test('unknown session, missing uid and unavailable auth fail closed',async t=>{
  const list=[[()=>Response.json({ok:false,uid}),401],[()=>Response.json({ok:true}),401],
    [()=>Response.json({}, {status:401}),401],[()=>{throw Error('private')},503],[()=>Response.json({uid:'x'.repeat(70000)}),503]];
  for(const [auth,status] of list){
    const f=await fixture(t,{},{auth});
    assert.equal((await f.call('tts',{text:'hello'},'other')).status,401);
    assert.equal(f.checks.length,0);
    assert.equal((await f.call('tts',{text:'hello'})).status,status);
    assert.equal(f.provider.length,0);
  }
});
test('bounds are enforced before provider calls and after responses',async t=>{
  const f=await fixture(t,{VOICE_MAX_OUTPUT_BYTES:'256'});
  assert.equal((await f.call('asr',Buffer.alloc(8*1024*1024+1))).status,413);
  assert.equal((await f.call('asr',wav(16000*121))).status,413);
  assert.equal((await f.call('asr',Buffer.from('no wav'))).status,400);
  const invalid=wav();invalid.writeUInt16LE(32,34);
  assert.equal((await f.call('asr',invalid)).status,400);
  assert.equal((await f.call('tts',{text:'字'.repeat(5001)})).status,413);
  assert.equal((await f.call('tts',{text:'text',model:'other'})).status,400);
  assert.equal(f.provider.length,0);
  assert.equal((await f.call('tts',{text:'ok'})).status,502);
  assert.equal(f.provider.length,1);
});
test('user and global budgets survive restart and do not share the same subject',async t=>{
  const f=await fixture(t,{VOICE_USER_ASR_SECONDS:1,VOICE_GLOBAL_ASR_SECONDS:2,VOICE_USER_TTS_UNITS:4,VOICE_GLOBAL_TTS_UNITS:5});
  assert.equal((await f.call('asr',wav())).status,200);
  assert.equal((await f.call('tts',{text:'测试'})).status,200);
  await f.restart();
  assert.equal((await f.call('asr',wav())).status,429);
  assert.equal((await f.call('tts',{text:'t'})).status,429);
  assert.equal((await f.call('asr',wav(),userB)).status,200);
  assert.equal((await f.call('tts',{text:'t'},userB)).status,200);
  assert.equal((await f.call('tts',{text:'x'},userB)).status,429);
  assert.equal(f.provider.length,4);
});
test('upstream failures do not leak secrets or echo provider data',async t=>{
  for(const provider of [()=>Response.json({error:key},{status:401}),()=>{throw Error(key)},()=>sound(Buffer.from(key)),()=>Response.json({foo:key})]){
    const f=await fixture(t,{},{provider});
    const res=await f.call('tts',{text:'example'});
    assert.ok([502,503].includes(res.status));
    assert.equal((await res.text()).includes(key),false);
  }
});
test('per-user and global rate limits apply before costly calls',async t=>{
  const f=await fixture(t,{VOICE_USER_RPM:1,VOICE_GLOBAL_RPM:2});
  assert.equal((await f.call('asr',wav())).status,200);
  assert.equal((await f.call('asr',wav())).status,429);
  assert.equal((await f.call('asr',wav(),userB)).status,200);
  assert.equal((await f.call('tts',{text:'a'},userB)).status,429);
  assert.equal(f.provider.length,2);
});

test('streamed WAV size sentinels are normalized before mobile playback',async t=>{
  const streamed=wav();
  streamed.writeUInt32LE(0xffffffff,4);
  streamed.writeUInt32LE(0xffffffff,40);
  const f=await fixture(t,{VOICE_DEEPSEEK_SPEAKER:'tide'},{provider:()=>sound(streamed)});
  const res=await f.call('tts',{text:'Test'});
  assert.equal(res.status,200);
  assert.deepEqual(Buffer.from(await res.arrayBuffer()),wav());
  assert.equal(JSON.parse(f.provider[0].req.body).voice_id,'tide');
  assert.equal((await f.call('chat',{text:'test'})).status,404);
  assert.equal(f.provider.length,1);
});
