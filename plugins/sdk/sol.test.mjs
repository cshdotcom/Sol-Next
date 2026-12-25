import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtemp,readFile,writeFile,rm} from 'node:fs/promises';
import {fileURLToPath} from 'node:url';
import {dirname,join} from 'node:path';
import {spawnSync} from 'node:child_process';
import {validate,scaffold,secretFindings,publicHttps,previewRequest,sha256,MAX_BYTES} from './sol.mjs';
import worker from './worker.mjs';
const here=dirname(fileURLToPath(import.meta.url));
const base=()=>scaffold('dev.test.tool','Test tool');
const run=(...args)=>spawnSync(process.execPath,[join(here,'sol.mjs'),...args],{encoding:'utf8'});
const fixture=async()=>mkdtemp(join(here,'.test-'));

test('all four scaffolds match the manifest contract',()=>{
  for(const template of ['get','post','rpc','skill'])assert.deepEqual(validate(scaffold('dev.test.tool','Test tool',template)).errors,[]);
});
test('runtime field boundaries reject malformed manifests',()=>{
  for(const change of [{id:'UPPER.BAD'},{id:' dev.test.tool'},{name:'x'},{tagline:'short'},{version:123},{permissions:'network'},{quickActions:[{label:'a'}]},{httpTools:Array(33).fill(base().httpTools[0])},{description:'x'.repeat(65537)},{verified:'yes'}])assert.ok(validate({...base(),...change}).errors.length);
  assert.equal(validate({...base(),name:'🙂'.repeat(18)}).errors.length,0);
  assert.ok(validate({...base(),name:'🙂'.repeat(19)}).errors.length);
});
test('HTTP validation follows the one-argument GET POST and RPC contract',()=>{
  for(const changes of [{name:'0bad'},{argument:'x y'},{method:'PATCH'},{method:'GET',rpcMethod:'unused'},{method:'JSON-RPC'},{description:'x'.repeat(241)},{endpoint:'https://example.com/tool?q=a'}])assert.ok(validate({...base(),httpTools:[{...base().httpTools[0],...changes}]}).errors.length);
  const tool=base().httpTools[0];assert.ok(validate({...base(),httpTools:[tool,{...tool,name:tool.name.toUpperCase()}]}).errors.some(x=>x.includes('unique')));
});
test('offline URL checks reject local addresses and embedded credentials',()=>{
  for(const u of ['http://example.com','https://localhost/x','https://127.0.0.1','https://0x7f000001','https://10.2.3.4','https://169.254.169.254','https://172.18.0.1','https://192.168.1.2','https://[::1]','https://[fd12::1]','https://user:pass@example.com'])assert.equal(publicHttps(u),false,u);
  assert.equal(publicHttps('https://api.github.com/search/repositories'),true);
  assert.equal(publicHttps('https://example.com/x#part',true),false);
});
test('secrets are reported by location without leaking their values',()=>{
  const secret='sk-'+'X'.repeat(25);
  const hits=secretFindings({httpTools:[{endpoint:'https://example.com',apiKey:secret}],systemPromptRule:'Authorization: Bearer '+'Z'.repeat(28)});
  assert.ok(hits.length>=2);assert.ok(hits.some(x=>x.includes('httpTools[0].apiKey')));assert.ok(hits.every(x=>!x.includes(secret)));
  assert.ok(validate({...base(),secret:'password-value'}).errors.length);
});
test('request preview encodes values and does not perform network calls',()=>{
  const input='黄叶 & + #树🙂';const get=previewRequest(base(),'lookup',input);
  assert.equal(new URL(get.url).searchParams.get('q'),input);assert.equal(get.method,'GET');assert.equal(get.body,undefined);
  const post=previewRequest(scaffold('dev.test.post','Test post','post'),'lookup',input);assert.deepEqual(JSON.parse(post.body),{text:input});
  const rpc=previewRequest(scaffold('dev.test.rpc','Test RPC','rpc'),'lookup',input);assert.deepEqual(JSON.parse(rpc.body),{jsonrpc:'2.0',id:1,method:'text.inspect',params:{text:input}});
  assert.throws(()=>previewRequest(base(),'lookup','x'.repeat(16385)));
});
test('CLI init build and registry produce importable reproducible JSON',async()=>{
  const temp=await fixture();try{
    const project=join(temp,'my-plugin');assert.equal(run('init',project,'--id','dev.test.created','--name','Created tool').status,0);
    const input=join(project,'sol-plugin.json');const original=await readFile(input);
    assert.equal(run('validate',input).status,0);
    const out=join(temp,'dist');assert.equal(run('build',input,'--out',out).status,0);
    const artifact=await readFile(join(out,'sol-plugin.json'));assert.equal(JSON.parse(artifact).verified,false);
    assert.equal((await readFile(join(out,'SHA256SUMS.txt'),'utf8')).split(' ')[0],sha256(artifact));
    const registry=join(temp,'registry.json');assert.equal(run('registry',input,'--out',registry).status,0);
    const first=await readFile(registry);assert.equal(JSON.parse(first).plugins[0].id,'dev.test.created');
    assert.equal(run('registry',input,'--out',registry).status,0);assert.deepEqual(await readFile(registry),first);
    assert.deepEqual(await readFile(input),original);
    assert.notEqual(run('registry',input,input,'--out',registry).status,0);
    assert.notEqual(run('init',project,'--id','dev.test.created','--name','Created tool').status,0);
  }finally{await rm(temp,{recursive:true,force:true});}
});
test('validation never writes artifacts after a secret or oversized file',async()=>{
  const temp=await fixture();try{
    const file=join(temp,'sol-plugin.json');await writeFile(file,JSON.stringify({...base(),apiKey:'X'.repeat(35)}));
    const r=run('build',file,'--out',join(temp,'dist'));assert.notEqual(r.status,0);assert.ok(!r.stderr.includes('X'.repeat(35)));
    await assert.rejects(readFile(join(temp,'dist','sol-plugin.json')));
    await writeFile(file,' '.repeat(MAX_BYTES+1));assert.notEqual(run('validate',file).status,0);
  }finally{await rm(temp,{recursive:true,force:true});}
});
test('existing repository examples and registry remain valid',async()=>{
  const registry=JSON.parse(await readFile(join(here,'..','registry.json'),'utf8'));
  for(const m of registry.plugins)assert.deepEqual(validate(m).errors,[]);
  assert.deepEqual(validate(JSON.parse(await readFile(join(here,'..','example-plugin','sol-plugin.json'),'utf8'))).errors,[]);
  for(const folder of ['public-get','public-post','json-rpc'])assert.deepEqual(validate(JSON.parse(await readFile(join(here,'examples',folder,'sol-plugin.json'),'utf8'))).errors,[]);
});
test('Worker examples can be tested fully in process without a listening socket',async()=>{
  const token='local-test-placeholder';const headers={'Content-Type':'application/json',Authorization:`Bearer ${token}`};
  const rpc={jsonrpc:'2.0',id:1,method:'text.inspect',params:{text:'你好\nworld'}};
  const r=await worker.fetch(new Request('https://example.com/rpc',{method:'POST',headers,body:JSON.stringify(rpc)}),{SOL_PLUGIN_TOKEN:token});
  assert.deepEqual(await r.json(),{jsonrpc:'2.0',id:1,result:{utf16Length:8,codePoints:8,lines:2}});
  assert.equal((await worker.fetch(new Request('https://example.com/rpc',{method:'POST',body:'{}'}),{SOL_PLUGIN_TOKEN:token})).status,401);
  const post=await worker.fetch(new Request('https://example.com/post',{method:'POST',headers,body:JSON.stringify({text:'🙂'})}),{SOL_PLUGIN_TOKEN:token});
  assert.deepEqual(await post.json(),{utf16Length:2,codePoints:1,lines:1});
});
test('directory and registry inputs cannot be overwritten by either output',async()=>{
  const temp=await fixture();try {
    const input=join(temp,'sol-plugin.json');
    for(const contents of [base(),{schemaVersion:1,plugins:[base()]}]) {
      const original=JSON.stringify(contents);
      await writeFile(input,original);
      for(const [command,out] of [['build',temp],['registry',input]]) {
        const result=run(command,temp,'--out',out);
        assert.notEqual(result.status,0);
        assert.match(result.stderr,/separate from source/);
        assert.equal(await readFile(input,'utf8'),original);
        await assert.rejects(readFile(join(temp,'SHA256SUMS.txt')),{code:'ENOENT'});
      }
    }
    const checksum=join(temp,'SHA256SUMS.txt');
    const original=JSON.stringify(base());
    await writeFile(checksum,original);
    assert.notEqual(run('build',checksum,'--out',temp).status,0);
    assert.equal(await readFile(checksum,'utf8'),original);
    assert.equal(await readFile(input,'utf8'),JSON.stringify({schemaVersion:1,plugins:[base()]}));
  } finally { await rm(temp,{recursive:true,force:true}); }
});
