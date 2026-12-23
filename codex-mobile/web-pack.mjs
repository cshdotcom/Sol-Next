// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
// Flat URL -> [offset, stored length, encoding] index. No resource is fetched
// at runtime. Each encoded range can be read independently by the local server.
import fs from "node:fs";
import path from "node:path";
import zlib from "node:zlib";
import {createHash} from "node:crypto";

const gzipFiles=/\.(?:m?js|css|svg|json|wasm|txt|html|xml|map)$/i;
const extraFiles=/\.(?:data|wav|ttf|woff|mts)$|\/apple-app-site-association$/i;
const options={params:{[zlib.constants.BROTLI_PARAM_QUALITY]:7}};
const decode=(bytes,codec)=>codec===2?zlib.brotliDecompressSync(bytes):codec===1?zlib.gunzipSync(bytes):bytes;
function readRange(fd,[offset,size]){
  const bytes=Buffer.allocUnsafe(size);
  let pos=0;
  while(pos<size){
    const count=fs.readSync(fd,bytes,pos,size-pos,offset+pos);
    if(!count)throw Error("Truncated web pack");
    pos+=count;
  }
  return bytes;
}

export function checkWebIndex(index,size){
  if(!index||typeof index!=="object"||Array.isArray(index)||!size)throw Error("Empty web pack");
  const ranges=new Map(), entries=Object.entries(index);
  for(const [name,range] of entries){
    if(!name.startsWith("/")||name.includes("\\")||name.includes("\0")||path.posix.normalize(name)!==name||
       !Array.isArray(range)||range.length!==3)throw Error("Invalid desktop web index entry "+name);
    const [offset,length,codec]=range;
    if(!Number.isSafeInteger(offset)||offset<0||!Number.isSafeInteger(length)||length<1||
       length>size-offset||![0,1,2].includes(codec))throw Error("Invalid desktop web range "+name);
    const existing=ranges.get(offset);
    if(existing&&(existing[1]!==length||existing[2]!==codec))throw Error("Conflicting web alias "+name);
    ranges.set(offset,range);
  }
  let end=0;
  for(const [offset,length] of [...ranges.values()].sort((a,b)=>a[0]-b[0])){
    if(offset!==end)throw Error("Gap or overlapping web ranges");
    end+=length;
  }
  if(end!==size)throw Error("Desktop web pack size mismatch");
  return entries;
}

// Consume one file at a time. Retain only hashes and ranges, not the decoded
// renderer. Compare decoded bytes before sharing even a matching SHA-256.
export function writeWebPack(runtime,assets){
  const pack=path.join(runtime,"web.pack"),index=path.join(runtime,"web.index.json");
  const ranges=new Map(),ix=Object.create(null);
  const fd=fs.openSync(pack+".tmp","w+");
  let offset=0;
  try{
    for(const [name,bytes,encoding=0] of assets){
      if(Object.hasOwn(ix,name))throw Error("Duplicate web asset "+name);
      const raw=decode(bytes,encoding);
      const key=createHash("sha256").update(raw).digest("hex");
      const previous=ranges.get(key);
      if(previous){
        if(!decode(readRange(fd,previous),previous[2]).equals(raw))throw Error("Web asset hash collision");
        ix[name]=previous;
        continue;
      }
      let stored=bytes,codec=encoding;
      if(!encoding&&gzipFiles.test(name)){
        stored=zlib.gzipSync(raw,{level:4});codec=1;
      }
      if(stored.length>60&&(codec===1||extraFiles.test(name))){
        const br=zlib.brotliCompressSync(raw,options);
        if(br.length<stored.length){stored=br;codec=2}
      }
      if(!decode(stored,codec).equals(raw))throw Error("Web asset round trip failed "+name);
      ix[name]=[offset,stored.length,codec];
      ranges.set(key,ix[name]);
      fs.writeFileSync(fd,stored);
      offset+=stored.length;
    }
    const entries=checkWebIndex(ix,fs.fstatSync(fd).size);
    fs.writeFileSync(index+".tmp",JSON.stringify(ix));
    fs.renameSync(pack+".tmp",pack);
    fs.renameSync(index+".tmp",index);
    console.log("Indexed",entries.length,"desktop web assets,",ranges.size,"unique,",offset,"bytes");
  } finally {
    fs.closeSync(fd);
    fs.rmSync(pack+".tmp",{force:true});
    fs.rmSync(index+".tmp",{force:true});
  }
}

export function upgradeWebPack(runtime){
  const pack=path.join(runtime,"web.pack"),size=fs.statSync(pack).size;
  const entries=checkWebIndex(JSON.parse(fs.readFileSync(path.join(runtime,"web.index.json"),"utf8")),size);
  if(entries.some(([,range])=>range[2]===2)){
    console.log("Reused",entries.length,"desktop web assets",size,"bytes");
    return;
  }
  const fd=fs.openSync(pack,"r");
  function* assets(){
    for(const [name,range] of entries)yield [name,readRange(fd,range),range[2]];
  }
  try{writeWebPack(runtime,assets())}finally{fs.closeSync(fd)}
}
