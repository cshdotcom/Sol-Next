// Optional Cloudflare Worker example. Importing this module does not start a server.
function inspect(text) {
  return { utf16Length: text.length, codePoints: [...text].length, lines: text.split('\n').length };
}
const reply = (status, body) => new Response(JSON.stringify(body), {status, headers:{'Content-Type':'application/json; charset=utf-8','Cache-Control':'no-store'}});
export default {
  async fetch(request, env) {
    if (!env.SOL_PLUGIN_TOKEN) return reply(503,{error:'Configure the server-side token before use'});
    if (request.headers.get('Authorization') !== `Bearer ${env.SOL_PLUGIN_TOKEN}`) return reply(401,{error:'Unauthorized'});
    const path = new URL(request.url).pathname;
    if(request.method!=='POST' || !['/post','/rpc'].includes(path))return reply(404,{error:'Not found'});
    if(!request.headers.get('Content-Type')?.toLowerCase().startsWith('application/json'))return reply(415,{error:'Use application/json'});
    const raw=await request.text();if(raw.length>24000)return reply(413,{error:'Request too large'});
    let data;try{data=JSON.parse(raw);}catch{return reply(400,{error:'Invalid JSON'});}
    if(path==='/post')return typeof data?.text==='string' && data.text.length<=16384
      ?reply(200,inspect(data.text)):reply(400,{error:'text must be a string of at most 16384 characters'});
    const id=typeof data?.id==='string' || typeof data?.id==='number'?data.id:null;
    const failure=(code,message)=>reply(200,{jsonrpc:'2.0',id,error:{code,message}});
    if(data?.jsonrpc!=='2.0' || id===null)return failure(-32600,'Invalid request');
    if(data.method!=='text.inspect')return failure(-32601,'Method not found');
    if(typeof data.params?.text!=='string' || data.params.text.length>16384)return failure(-32602,'Invalid params');
    return reply(200,{jsonrpc:'2.0',id,result:inspect(data.params.text)});
  }
};
