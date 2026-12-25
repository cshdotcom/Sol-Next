import { reject } from './limits.mjs';
const rates=new Set([8000,16000,22050,24000,32000,44100,48000]);
const tag=(buf,pos)=>buf.toString('latin1',pos,pos+4);

// Validate container sizes before accepting the recording or charging quota.
// Strip optional metadata chunks so filenames or device tags never go upstream.
export function pcmWav(buf,upstream=false){
  const bad=()=>reject(upstream?502:400,upstream?'bad_provider_response':'invalid_wav');
  if(buf.length<44||tag(buf,0)!=='RIFF'||tag(buf,8)!=='WAVE')bad();
  const size=buf.readUInt32LE(4);
  const unknown=n=>upstream&&(n===0||n===0xffffffff);
  if(size!==buf.length-8&&!unknown(size))bad();
  let format,bytes;
  let offset=12;
  while(offset+8<=buf.length){
    const name=tag(buf,offset);
    let length=buf.readUInt32LE(offset+4);
    offset+=8;
    if(name==='data'&&unknown(length))length=buf.length-offset;
    if(offset+length>buf.length)bad();
    if(name==='fmt '){
      if(format||length<16)bad();
      format=buf.subarray(offset,offset+16);
    }else if(name==='data'){
      if(bytes||length===0)bad();
      bytes=buf.subarray(offset,offset+length);
    }
    offset+=length+(length&1);
  }
  if(offset!==buf.length||!format||!bytes||format.readUInt16LE(0)!==1||format.readUInt16LE(14)!==16)bad();
  const channels=format.readUInt16LE(2),hz=format.readUInt32LE(4);
  const stride=channels*2;
  if((channels!==1&&channels!==2)||!rates.has(hz)||format.readUInt32LE(8)!==hz*stride||
    format.readUInt16LE(12)!==stride||bytes.length%stride!==0)bad();
  const seconds=Math.ceil(bytes.length/(hz*stride));
  if(!upstream&&seconds>120)reject(413,'too_long');
  if(upstream&&seconds>1800)bad();
  const header=Buffer.alloc(44);
  header.write('RIFF');header.writeUInt32LE(36+bytes.length,4);header.write('WAVEfmt ',8);
  header.writeUInt32LE(16,16);format.copy(header,20);header.write('data',36);
  header.writeUInt32LE(bytes.length,40);
  return {wav:Buffer.concat([header,bytes]),seconds};
}
export function textUnits(s){
  let units=0;
  for(const c of s)units+=/\p{Script=Han}/u.test(c)?2:1;
  return units;
}
