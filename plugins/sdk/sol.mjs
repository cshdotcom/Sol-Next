#!/usr/bin/env node
import { readFile, writeFile, mkdir, readdir, stat, rename } from 'node:fs/promises';
import { resolve, dirname, basename, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { createHash } from 'node:crypto';
import { isIP } from 'node:net';

export const MAX_BYTES = 512 * 1024;
const KEY = /^[a-zA-Z][a-zA-Z0-9._-]{0,79}$/;
const ID = /^[a-z0-9][a-z0-9._-]{3,63}$/;
const FIELDS = new Set(['id','name','tagline','description','version','authorName','authorHandle','category','kind','iconEmoji','brandId','repoUrl','mcpEndpointUrl','permissions','slashCommands','systemPromptRule','quickActions','downloads','stars','verified','createdAtMs','httpTools']);
const SECRET_KEY = /^(?:api[_-]?key|api[_-]?token|access[_-]?token|refresh[_-]?token|token|bearer(?:[_-]?token)?|authorization|password|client[_-]?secret|private[_-]?key|secret[_-]?key|secret)$/i;
const SECRET_VALUE = /(?:\bsk-(?:proj-)?[a-zA-Z0-9_-]{16,}|\bgh[pousr]_[a-zA-Z0-9]{20,}|\bgithub_pat_[a-zA-Z0-9_]{20,}|\bAIza[a-zA-Z0-9_-]{25,}|\bxox[baprs]-[a-zA-Z0-9-]{15,}|-----BEGIN (?:RSA |EC |OPENSSH )?PRIVATE KEY-----|\bBearer\s+[a-zA-Z0-9._~+/-]{16,}|[?&](?:api_key|token|secret|password)=[^&\s]{4,})/i;
const placeholder = value => /^(?:YOUR[_ -]|REPLACE[_ -]|\$\{|<|\*{3}|example$|placeholder$)/i.test(value);
const record = value => value !== null && typeof value === 'object' && !Array.isArray(value);
export const sha256 = data => createHash('sha256').update(data).digest('hex');

export function secretFindings(value, at = '$', depth = 0) {
  if(depth>64)return [`${at}: nesting exceeds the SDK inspection limit`];
  const hits = [];
  if (typeof value === 'string' && SECRET_VALUE.test(value)) hits.push(`${at}: possible plaintext credential`);
  if (Array.isArray(value)) value.forEach((v,i) => hits.push(...secretFindings(v,`${at}[${i}]`,depth+1)));
  else if (record(value)) for (const [key,item] of Object.entries(value)) {
    const location = `${at}.${key}`;
    if (SECRET_KEY.test(key) && typeof item === 'string' && item.trim() && !placeholder(item)) hits.push(`${location}: secret field must not contain a credential`);
    hits.push(...secretFindings(item,location,depth+1));
  }
  return [...new Set(hits)];
}

export function publicHttps(raw, strict = false) {
  if (typeof raw !== 'string' || raw.length > 2048) return false;
  try {
    const u = new URL(raw);
    const host = u.hostname.toLowerCase().replace(/^\[|\]$/g,'').replace(/\.$/,'');
    if (u.protocol !== 'https:' || u.username || u.password || (strict && (u.search || u.hash))) return false;
    if (!host.includes('.') && isIP(host) !== 6) return false;
    if (/^(?:localhost|metadata|instance-data)$/.test(host) || /\.(?:localhost|local|internal|home\.arpa|test|invalid)$/.test(host)) return false;
    if (isIP(host) === 4) {
      const [a,b] = host.split('.').map(Number);
      if ([0,10,127].includes(a) || a >= 224 || (a===169 && b===254) || (a===172 && b>=16 && b<=31) || (a===192 && b===168) || (a===100 && b>=64 && b<=127)) return false;
    }
    if (isIP(host) === 6 && (/^(?:::|fc|fd|fe8|fe9|fea|feb|ff)/i.test(host) || host.includes('ffff:'))) return false;
    return true;
  } catch { return false; }
}

export function validate(manifest) {
  const errors = [], warnings = [];
  const fail = (field,message) => errors.push(`${field}: ${message}`);
  if (!record(manifest)) return { errors:['$: manifest must be a JSON object'], warnings };
  const m = manifest;
  for (const field of ['id','name','tagline']) if (typeof m[field] !== 'string') fail(field,'required string');
  if (typeof m.id === 'string' && !ID.test(m.id)) fail('id','4–64 lowercase letters, digits, dots, underscores or hyphens');
  if (typeof m.name === 'string' && (m.name.trim().length<2 || m.name.trim().length>36)) fail('name','2–36 UTF-16 characters after trimming');
  if (typeof m.tagline === 'string' && (m.tagline.trim().length<6 || m.tagline.length>1024)) fail('tagline','at least 6 characters after trimming and at most 1024 characters');
  const limits = {description:65536,version:64,systemPromptRule:65536,authorName:65536,authorHandle:65536,category:65536,kind:65536,iconEmoji:65536,brandId:65536,repoUrl:2048,mcpEndpointUrl:2048};
  for (const [field,max] of Object.entries(limits)) if (field in m && (typeof m[field] !== 'string' || m[field].length>max)) fail(field,`string of at most ${max} characters required`);
  for (const field of ['repoUrl','mcpEndpointUrl']) if (typeof m[field]==='string' && m[field].trim() && !publicHttps(m[field])) fail(field,'public HTTPS URL without embedded credentials required');
  for (const field of ['permissions','slashCommands']) if (field in m && (!Array.isArray(m[field]) || m[field].length>64 || m[field].some(x=>typeof x!=='string'))) fail(field,'array of at most 64 strings required');
  if ('quickActions' in m) {
    if (!Array.isArray(m.quickActions) || m.quickActions.length>32) fail('quickActions','array of at most 32 actions required');
    else m.quickActions.forEach((a,i)=>{
      if (!record(a) || typeof a.label!=='string' || a.label.length>120 || typeof a.prompt!=='string' || a.prompt.length>32000) fail(`quickActions[${i}]`,'label up to 120 and prompt up to 32000 characters required');
    });
  }
  if ('httpTools' in m) {
    if (!Array.isArray(m.httpTools) || m.httpTools.length>32) fail('httpTools','array of at most 32 tools required');
    else {
      const names=new Set();
      m.httpTools.forEach((t,i)=>{
        const at=`httpTools[${i}]`;
        if (!record(t)) {fail(at,'object required');return;}
        const method=t.method ?? 'GET', argument=t.argument ?? 'q', rpc=t.rpcMethod ?? '';
        if (typeof t.name!=='string' || !KEY.test(t.name) || typeof argument!=='string' || !KEY.test(argument)) fail(at,'invalid tool name or argument key');
        if (typeof t.name==='string') {const key=t.name.toLowerCase();if(names.has(key))fail(at,'tool names must be unique ignoring case');names.add(key);}
        if (!['GET','POST','JSON-RPC'].includes(method) || (method==='JSON-RPC' ? typeof rpc!=='string' || !KEY.test(rpc) : rpc!=='')) fail(at,'invalid HTTP method or rpcMethod');
        if ('description' in t && (typeof t.description!=='string' || t.description.length>240)) fail(at,'description must be at most 240 characters');
        if (!publicHttps(t.endpoint,true)) fail(at,'endpoint must be public HTTPS without credentials, query or fragment');
        for(const key of Object.keys(t))if(!['name','endpoint','method','argument','rpcMethod','description'].includes(key))warnings.push(`${at}.${key}: runtime ignores this field`);
      });
    }
  }
  if (!(typeof m.systemPromptRule==='string' && m.systemPromptRule.trim()) && !(typeof m.mcpEndpointUrl==='string' && m.mcpEndpointUrl.trim()) && !(Array.isArray(m.quickActions) && m.quickActions.length) && !(Array.isArray(m.httpTools) && m.httpTools.length)) fail('$','provide an agent rule, MCP endpoint, quick action or HTTP tool');
  for(const key of ['downloads','stars','createdAtMs'])if(key in m && (!Number.isSafeInteger(m[key]) || (key!=='createdAtMs' && (m[key]<-2147483648 || m[key]>2147483647))))fail(key,'integer in the runtime range required');
  if('verified' in m && typeof m.verified!=='boolean')fail('verified','boolean required');
  if(m.verified===true)warnings.push('verified: local imports are unverified; build resets this claim');
  for(const key of Object.keys(m))if(!FIELDS.has(key))warnings.push(`${key}: runtime ignores this field`);
  if(m.category && !['productivity','developer','ai_tools','mcp','automation','life'].includes(m.category))warnings.push('category: use a category shown in the plugin workspace');
  if(m.kind && !['skill_pack','mcp','workflow','action_bundle'].includes(m.kind))warnings.push('kind: use a supported presentation kind');
  errors.push(...secretFindings(m));
  if(Buffer.byteLength(JSON.stringify(m),'utf8')>MAX_BYTES)fail('$','manifest exceeds the 512 KiB import limit');
  return { errors:[...new Set(errors)], warnings:[...new Set(warnings)] };
}

export function scaffold(id,name,template='get') {
  if(!['get','post','rpc','skill'].includes(template))throw new Error('template must be get, post, rpc or skill');
  const m={id,name,tagline:'A small user-controlled Sol Next tool',version:'1.0.0',authorName:'Your name',category:'developer',kind:template==='skill'?'skill_pack':'action_bundle',permissions:template==='skill'?[]:['network'],slashCommands:[],systemPromptRule:'Use this tool only for the user-requested input. Review returned content before using it.'};
  if(template!=='skill')m.httpTools=[{name:'lookup',endpoint:template==='get'?'https://api.github.com/search/repositories':template==='post'?'https://httpbin.org/post':'https://example.com/rpc',method:template==='get'?'GET':template==='post'?'POST':'JSON-RPC',argument:template==='get'?'q':'text',rpcMethod:template==='rpc'?'text.inspect':'',description:'Process the text entered by the user'}];
  return m;
}

export function previewRequest(manifest,toolName,input) {
  const check=validate(manifest);if(check.errors.length)throw new Error(check.errors.join('\n'));
  if(typeof input!=='string' || input.length>16384)throw new Error('input must be a string of at most 16384 characters');
  const tool=manifest.httpTools?.find(t=>t.name===toolName);if(!tool)throw new Error('tool not found');
  const method=tool.method ?? 'GET', parameter=tool.argument ?? 'q';
  const url=new URL(tool.endpoint);
  const body=method==='JSON-RPC'?{jsonrpc:'2.0',id:1,method:tool.rpcMethod,params:{[parameter]:input}}:{[parameter]:input};
  if(method==='GET')url.searchParams.append(parameter,input);
  return {method:method==='GET'?'GET':'POST',url:url.href,headers:{Accept:'application/json, text/plain',...(method==='GET'?{}:{'Content-Type':'application/json; charset=utf-8'})},...(method==='GET'?{}:{body:JSON.stringify(body)})};
}

export async function readJson(file) {
  const data=await readFile(file);if(data.length>MAX_BYTES)throw new Error(`${file}: exceeds 512 KiB`);
  try {return JSON.parse(new TextDecoder('utf-8',{fatal:true}).decode(data));}catch{throw new Error(`${file}: invalid UTF-8 JSON`);}
}
async function manifests(path) {
  const info=await stat(path);
  if(info.isDirectory()) {
    const result=[];
    for(const entry of (await readdir(path,{withFileTypes:true})).sort((a,b)=>a.name.localeCompare(b.name))) {
      if(entry.isSymbolicLink() || ['.git','node_modules','dist'].includes(entry.name))continue;
      if(entry.isDirectory() || entry.name==='sol-plugin.json')result.push(...await manifests(join(path,entry.name)));
    }
    return result;
  }
  const value=await readJson(path);
  if(record(value) && Array.isArray(value.plugins))return value.plugins.map((manifest,index)=>({manifest,file:`${path}#plugins[${index}]`,source:path}));
  return [{manifest:value,file:path,source:path}];
}
// A directory argument expands to real source files. Reject collisions before
// writing either artifact, including aliases on case-insensitive filesystems.
async function checkDestination(file,entries) {
  let target;
  try { target=await stat(file,{bigint:true}); }
  catch(error) { if(error.code==='ENOENT')return;throw error; }
  for(const path of new Set(entries.map(e=>e.source))) {
    const source=await stat(path,{bigint:true});
    if(source.dev===target.dev && source.ino===target.ino)throw new Error('Choose an output separate from source manifests');
  }
}
async function writeAtomic(file,value) {
  await mkdir(dirname(file),{recursive:true});
  const raw=JSON.stringify(value,null,2)+'\n';
  if(Buffer.byteLength(raw)>MAX_BYTES)throw new Error('Output exceeds the 512 KiB import limit; split the registry');
  const temporary=`${file}.${process.pid}.tmp`;
  await writeFile(temporary,raw,{flag:'wx'});await rename(temporary,file);
  return {file,bytes:Buffer.byteLength(raw),sha256:sha256(raw)};
}
function parseArguments(argv) {
  const options={},paths=[];
  for(let i=0;i<argv.length;i++) {
    if(argv[i].startsWith('--')) {
      const flag=argv[i].slice(2);if(!['id','name','template','out','input'].includes(flag))throw new Error(`Unknown option --${flag}`);
      if(i+1>=argv.length)throw new Error(`Missing value for --${flag}`);options[flag]=argv[++i];
    } else paths.push(argv[i]);
  }
  return {options,paths};
}
export async function main(argv) {
  const command=argv[0];const {options,paths}=parseArguments(argv.slice(1));
  if(!command || command==='help') {console.log('Sol plugin SDK · Node 22+ · offline\ninit DIR --id ID --name NAME [--template get|post|rpc|skill]\nvalidate FILE_OR_DIR...\nbuild FILE --out DIRECTORY\nregistry FILE_OR_DIR... --out registry.json\nrequest FILE TOOL --input TEXT\nNo command performs HTTP requests, uploads or installations.');return;}
  if(command==='init') {
    if(paths.length!==1 || !options.id || !options.name)throw new Error('init requires DIR, --id and --name');
    const m=scaffold(options.id,options.name,options.template);
    const check=validate(m);if(check.errors.length)throw new Error(check.errors.join('\n'));
    const folder=resolve(paths[0]);await mkdir(folder,{recursive:false});
    const result=await writeAtomic(join(folder,'sol-plugin.json'),m);console.log(JSON.stringify(result));return;
  }
  if(command==='request') {
    if(paths.length!==2 || options.input===undefined)throw new Error('request requires FILE TOOL --input TEXT');
    console.log(JSON.stringify(previewRequest(await readJson(paths[0]),paths[1],options.input),null,2));return;
  }
  if(!['validate','build','registry'].includes(command) || !paths.length)throw new Error('See help for supported commands');
  const entries=(await Promise.all(paths.map(manifests))).flat();if(!entries.length)throw new Error('No sol-plugin.json files found');
  let failures=0;
  for(const e of entries) {
    const check=validate(e.manifest);failures+=check.errors.length;
    for(const warning of check.warnings)console.error(`${e.file}: warning: ${warning}`);
    for(const error of check.errors)console.error(`${e.file}: ${error}`);
  }
  if(failures)throw new Error(`${failures} validation error(s); no artifact written`);
  if(command==='validate') {console.log(`OK ${entries.length} manifest(s). Offline validation only; endpoint DNS and availability are checked at runtime.`);return;}
  if(!options.out)throw new Error('--out is required');
  if(command==='build') {
    if(entries.length!==1)throw new Error('build accepts one manifest');
    const output=join(resolve(options.out),'sol-plugin.json');
    const checksum=join(dirname(output),'SHA256SUMS.txt');
    await checkDestination(output,entries);
    await checkDestination(checksum,entries);
    const artifact=await writeAtomic(output,{...entries[0].manifest,verified:false,downloads:0,stars:0});
    await writeFile(checksum,`${artifact.sha256}  sol-plugin.json\n`);
    console.log(JSON.stringify(artifact));return;
  }
  const ids=new Set();for(const {manifest:m} of entries){if(ids.has(m.id))throw new Error(`Duplicate plugin ID: ${m.id}`);ids.add(m.id);}
  if(entries.length>100)throw new Error('Registry has more than 100 entries; split it into separate catalogs');
  const output=resolve(options.out);await checkDestination(output,entries);
  const plugins=entries.map(e=>e.manifest).sort((a,b)=>a.id.localeCompare(b.id));
  console.log(JSON.stringify(await writeAtomic(output,{schemaVersion:1,plugins})));
}
if(process.argv[1] && import.meta.url===pathToFileURL(resolve(process.argv[1])).href)main(process.argv.slice(2)).catch(error=>{console.error(error.message);process.exitCode=1;});
