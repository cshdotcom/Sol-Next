import {test} from 'node:test';
import assert from 'node:assert/strict';
import {once} from 'node:events';
import {randomUUID, createHash} from 'node:crypto';
import {mkdtemp,mkdir,rm,readFile,writeFile,access} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {createCommunity} from '../server.mjs';

async function fixture(t,options={}){
  const root=await mkdtemp(join(tmpdir(),'cg-community-'));
  const dir=join(root,'db'),files=join(root,'volume');
  await mkdir(files);
  let app,base;
  async function start(){
    app=createCommunity({dir,files,maxBytes:32,quota:40,...options});
    app.server.listen(0,'127.0.0.1');
    await once(app.server,'listening');
    base='http://127.0.0.1:'+app.server.address().port;
  }
  async function stop(){
    if(!app.server.listening)return;
    app.server.close();
    await once(app.server,'close');
  }
  await start();
  t.after(async()=>{await stop();await rm(root,{recursive:true,force:true})});
  function client(){
    const who={cookie:'',id:''};
    async function call(path,body,status=200,headers={}){
      const raw=Buffer.isBuffer(body);
      const res=await fetch(base+path,{
        method:body===undefined?'GET':'POST',
        headers:{cookie:who.cookie,origin:base,'x-community-user':who.id,
          'content-type':raw?'application/octet-stream':'application/json',...headers},
        body:raw?body:JSON.stringify(body)
      });
      assert.equal(res.status,status,path+' '+res.status);
      if(res.headers.get('content-type').startsWith('application/octet-stream')){
        assert.match(res.headers.get('content-disposition'),/^attachment;/);
        return Buffer.from(await res.arrayBuffer());
      }
      const obj=await res.json();
      if(res.headers.has('set-cookie')){
        who.cookie=res.headers.get('set-cookie').split(';')[0];
        who.id=obj.user?.id||'';
      }
      return obj;
    }
    return Object.assign(call,{who,register:name=>call('/api/register',{name,password:'temporary local password'})});
  }
  return {client,dir,files,base:()=>base,restart:async()=>{await stop();await start()},store:()=>app.store};
}
const sample={title:'演示 Demo',summary:'Description',kind:'skill',license:'MIT',body:'Text',tags:'工具, Example',notes:'First release',version:'1.0.0',files:[],publish:true};

test('private draft, attachments, immutable releases, optimistic saves and restart',async t=>{
  const f=await fixture(t);
  const a=f.client(),b=f.client(),anon=f.client();
  await a.register('User_one');await b.register('User_two');
  const bytes=Buffer.from('你好 World');
  const file=await a('/api/files?name='+encodeURIComponent('你好.txt'),bytes,201);
  assert.equal(file.digest,createHash('sha256').update(bytes).digest('hex'));
  assert.deepEqual(await readFile(join(f.files,'codex-go-community-files',file.id)),bytes);
  const data={...sample,files:[file.id]};
  await b('/api/projects',data,404);
  const draft=await a('/api/projects',{...data,publish:false});
  const url='/api/projects/'+draft.id;
  const download='/api/files/'+file.id;
  await anon(url,undefined,404);await b(url+'?draft=1',undefined,404);
  await b(download,undefined,404);await anon(download,undefined,404);
  assert.deepEqual(await a(download),bytes);
  assert.equal((await b('/api/projects?tab=drafts')).items.length,0);
  assert.equal((await a('/api/projects?tab=drafts')).items[0].release,draft.release);
  assert.equal((await anon('/api/projects')).items.length,0);
  const first=await a('/api/projects',{...data,id:draft.id,draft:draft.release});
  assert.deepEqual(await anon(download),bytes);
  assert.equal((await anon('/api/projects?kind=skill&q=DEMO+EXAMPLE')).items.length,1);
  assert.equal((await anon('/api/projects?q='+encodeURIComponent('演示'))).items.length,1);
  const next={...sample,id:first.id,current:first.release};
  assert.equal((await a('/api/projects',next,409)).error,'versionUsed');
  const secondDraft=await a('/api/projects',{...next,publish:false,version:'2.0.0',title:'Private'});
  assert.equal((await anon(url)).title,data.title);
  assert.equal((await b(url)).draft,undefined);
  await b(url+'?release='+secondDraft.release,undefined,404);
  await a('/api/projects',{...next,version:'2.0.0'},409);
  await a(url+'/delete',{expected:first.release},409);
  const latest=await a('/api/projects',{...next,draft:secondDraft.release,version:'2.0.0'});
  await f.restart();
  assert.equal((await a('/api/me')).user.name,'User_one');
  assert.equal((await anon(url)).versions.length,2);
  assert.equal((await anon(url)).files.length,0);
  assert.equal((await anon(url+'?release='+first.release)).files[0].name,'你好.txt');
  assert.deepEqual(await anon(download),bytes);
  await b(url+'/delete',{expected:latest.release},404);
  await a(url+'/delete',{expected:latest.release});
  await anon(download,undefined,404);
});

test('reactions, discussion, report, moderation and visibility',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client(),guest=f.client();
  await a.register('Author');await b.register('Reader');
  const r=await a('/api/projects',sample),url='/api/projects/'+r.id;
  for(const action of ['like','save']){
    await guest(url+'/'+action,{active:true},401);
    await b(url+'/'+action,{active:true});
    assert.equal((await b(url+'/'+action,{active:true})).count,1);
  }
  assert.equal((await a('/api/projects?tab=saved')).items.length,0);
  assert.equal((await b('/api/projects?tab=saved')).items.length,1);
  await b(url+'/save',{active:false});
  assert.equal((await b('/api/projects?tab=saved')).items.length,0);
  await b(url+'/comments',{body:'<plain text>'},201);
  const [comment]=await guest(url+'/comments');
  assert.equal(comment.body,'<plain text>');
  await a(url+'/remove-comment',{comment:comment.id},404);
  await a(url+'/report',{comment:comment.id,reason:'Review'});
  await b(url+'/report',{reason:'Check release'});
  assert.equal(f.store().get('SELECT count(*) n FROM reports').n,2);
  await b(url+'/remove-comment',{comment:comment.id});
  assert.equal((await guest(url)).discussion,0);
  f.store().run('UPDATE projects SET hidden=1 WHERE id=?',r.id);
  await guest(url,undefined,404);
  assert.equal((await guest('/api/projects')).items.length,0);
});
test('session boundaries, quota, stale cleanup and independent volumes',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client();
  await a.register('Alpha');
  await b('/api/register',{name:'ALPHA',password:'temporary local password'},409);
  await b('/api/projects?tab=mine',undefined,401);
  await a('/api/projects',sample,409,{'x-community-user':'other'});
  await a('/api/projects',sample,403,{origin:'https://example.org'});
  await a('/api/files?name=empty',Buffer.alloc(0),413);
  await a('/api/files?name=large',Buffer.alloc(33),413);
  const file=await a('/api/files?name=valid',Buffer.alloc(32),201);
  await a('/api/files?name=second',Buffer.alloc(9),413);
  const unrelated=join(f.files,randomUUID());
  await writeFile(unrelated,'Unrelated file');
  f.store().run('UPDATE uploads SET created=0 WHERE id=?',file.id);
  f.store().clean();
  await assert.rejects(access(join(f.store().files,file.id)),{code:'ENOENT'});
  assert.equal(await readFile(unrelated,'utf8'),'Unrelated file');
  const old=a.who.cookie;
  await a('/api/logout',{});
  assert.equal((await a('/api/me',undefined,200,{cookie:old})).user,null);
  await a('/api/login',{name:'Alpha',password:'wrong password'},401);
  await a('/api/login',{name:'alpha',password:'temporary local password'});
  assert.equal((await a('/api/me')).user.name,'Alpha');
});

test('global room long poll, concurrent retries, withdrawal, moderation and account isolation',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client(),guest=f.client();
  await a.register('Luna');await b.register('Hugo');
  const initial=await b('/api/chat');
  assert.deepEqual(initial.items,[]);
  const send={body:'你好, world 🌐',nonce:randomUUID()};
  await guest('/api/chat',send,401);
  await a('/api/chat',send,409,{'x-community-user':b.who.id});
  await b('/api/chat',{...send,body:' '.repeat(3)},400);
  await b('/api/chat',{...send,body:'a'.repeat(2001)},400);
  await b('/api/chat?after=0&wait=90',undefined,400);
  const waiting=b('/api/chat?after='+initial.cursor+'&wait=3');
  const messages=await Promise.all(Array.from({length:8},()=>a('/api/chat',send)));
  const first=messages[0];
  assert.ok(messages.every(m=>m.id===first.id));
  const event=await waiting;
  assert.equal(event.user.id,b.who.id);assert.equal(event.cursor,first.id);
  assert.deepEqual(event.items,[{...first,mine:0}]);
  assert.deepEqual((await b('/api/chat?after='+event.cursor)).items,[]);
  await a('/api/chat',{...send,body:'changed'},409);
  const second=await b('/api/chat',send);
  assert.notEqual(second.id,first.id);
  const sequence=await guest('/api/chat');
  assert.equal(sequence.user,null);
  assert.deepEqual(sequence.items.map(m=>m.id),[first.id,second.id]);
  await b('/api/chat/report',{id:first.id,reason:'review'});
  await b('/api/chat/report',{id:first.id,reason:'modified reason'});
  assert.equal(f.store().get('SELECT count(*) n FROM chat_reports').n,1);
  await b('/api/chat/remove',{id:first.id},404);
  await a('/api/chat/remove',{id:first.id});
  const deleted=await b('/api/chat?after='+second.id);
  assert.deepEqual(deleted.removed,[first.id]);assert.ok(deleted.cursor>second.id);
  await a('/api/chat',send,409);
  await f.restart();
  assert.deepEqual((await b('/api/chat')).items,[second]);
  f.store().run('INSERT INTO chat_mutes VALUES(?,?)',a.who.id,Date.now());
  await a('/api/chat',{...send,nonce:randomUUID()},403);
  await b('/api/logout',{});
  assert.equal((await b('/api/chat')).user,null);
});
test('chat replay stays ordered through pagination with an independent per-account limit',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client();
  await a.register('One');await b.register('Two');
  const send=client=>client('/api/chat',{body:'test',nonce:randomUUID()});
  const ids=[];
  for(let i=0;i<30;i++)ids.push((await send(a)).id);
  await a('/api/chat',{body:'limited',nonce:randomUUID()},429);
  for(let i=0;i<23;i++)ids.push((await send(b)).id);
  const latest=await a('/api/chat');
  assert.equal(latest.items.length,50);assert.ok(latest.more);
  const earlier=await a('/api/chat?before='+latest.items[0].id);
  assert.deepEqual([...earlier.items,...latest.items].map(m=>m.id),ids);
  const backlog=await a('/api/chat?after=0');
  assert.ok(backlog.more);
  const rest=await a('/api/chat?after='+backlog.cursor);
  assert.deepEqual([...backlog.items,...rest.items].map(m=>m.id),ids);
});
test('uploaded tree, private text preview and resumable attachment download',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client();
  await a.register('Juno');
  for(const name of ['src/../lib','/file','lib\\src','lib//src'])await a('/api/files?name='+encodeURIComponent(name),Buffer.from('1'),400);
  const file=await a('/api/files?name=src%2Fhi.js',Buffer.from('hello'),201);
  const binary=await a('/api/files?name=src%2Fbinary',Buffer.from([1,2,0,4]),201);
  const other=await a('/api/files?name=src%2Fhi.js',Buffer.from('duplicate'),201);
  const prefix=await a('/api/files?name=src',Buffer.from('path'),201);
  for(const item of [other,prefix])await a('/api/projects',{...sample,files:[file.id,item.id]},409);
  const url='/api/files/'+file.id,preview=url+'/preview';
  const data={...sample,files:[file.id,binary.id]};
  const draft=await a('/api/projects',{...data,publish:false});
  assert.equal((await a(preview)).text,'hello');
  await b(preview,undefined,404);
  const repo=await a('/api/projects',{...data,id:draft.id,draft:draft.release});
  assert.equal((await b(preview)).text,'hello');
  assert.equal((await b('/api/files/'+binary.id+'/preview')).text,null);
  const head=await fetch(f.base()+url,{method:'HEAD'});
  assert.equal(head.headers.get('content-length'),'5');
  assert.equal(head.headers.get('accept-ranges'),'bytes');
  assert.ok(!head.headers.get('content-disposition').includes('src'));
  assert.equal((await b(url,undefined,206,{range:'bytes=0-1'})).toString(),'he');
  assert.equal((await b(url,undefined,206,{range:'bytes=2-','if-range':head.headers.get('etag')})).toString(),'llo');
  assert.equal((await b(url,undefined,206,{range:'bytes=-2'})).toString(),'lo');
  assert.equal((await b(url,undefined,200,{range:'bytes=2-','if-range':'"other"'})).toString(),'hello');
  const invalid=await fetch(f.base()+url,{headers:{range:'bytes=12-'}});
  assert.equal(invalid.status,416);assert.equal(invalid.headers.get('content-range'),'bytes */5');
  f.store().run('UPDATE projects SET hidden=1 WHERE id=?',repo.id);
  await b(preview,undefined,404);
});
test('stars, issues, project authority, visibility and shared thread numbering',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client(),c=f.client();
  await a.register('Owner');await b.register('Reader');await c.register('Other');
  const repo=await a('/api/projects',sample),url='/api/projects/'+repo.id;
  await b(url+'/like',{active:true});
  assert.equal((await b('/api/projects?tab=starred')).items[0].id,repo.id);
  const issues=url+'/issues';
  const {number}=await b(issues,{title:'Fix me',body:'Example'});
  assert.equal((await c(url)).issues,1);
  const issue=issues+'/'+number;
  await a(issue+'/comments',{body:'Done.'});
  assert.equal((await b(issue)).replies[0].author,'Owner');
  await c(issue+'/state',{state:'closed'},403);
  await a(issue+'/state',{state:'closed'});
  assert.equal((await c(url)).issues,0);
  assert.equal((await c(issues+'?state=closed')).items[0].number,number);
  await b(issue+'/state',{state:'open'});
  assert.equal((await c(issues)).items.length,1);
  await a(url+'/pulls/'+number,undefined,404);
  const fork=await b(url+'/fork',{});
  const branch=await b('/api/projects/'+fork.id);
  await b('/api/projects',{...sample,id:fork.id,current:branch.current,version:'2',body:'Different'});
  assert.equal((await b(url+'/pulls',{title:'New',source:fork.id})).number,number+1);
  f.store().run('UPDATE projects SET hidden=1 WHERE id=?',repo.id);
  await b(issue,undefined,404);
  await c(url+'/pulls',undefined,404);
  await b(issue+'/comments',{body:'hidden'},404);
});
test('fork merge checks both reviewed heads, protects unrelated changes and survives restart',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client(),c=f.client();
  await a.register('Owner');await b.register('Reviewer');await c.register('Visitor');
  const asset=await a('/api/files?name=src/app.js',Buffer.from('original'),201);
  const repo=await a('/api/projects',{...sample,files:[asset.id]}),url='/api/projects/'+repo.id;
  const pulls=url+'/pulls';
  await a(url+'/fork',{},403);
  const fork=await b(url+'/fork',{}),source='/api/projects/'+fork.id;
  assert.deepEqual(await b(url+'/fork',{}),fork);
  assert.equal((await b(url)).myFork,fork.id);
  assert.equal((await c(source)).parent.id,repo.id);
  assert.equal((await c(url)).forks,1);
  const request={title:'Propose an improvement',source:fork.id};
  await c(pulls,request,404);
  await b(pulls,request,409);
  const change=await b('/api/files?name=src/app.js',Buffer.from('updated'),201);
  const extra=await a('/api/files?name=src/preserved.js',Buffer.from('keep'),201);
  await c('/api/projects',{...sample,files:[change.id]},404);
  await a('/api/projects',{...sample,id:repo.id,current:repo.release,version:'2',files:[asset.id,extra.id]});
  const edit={...sample,id:fork.id,current:(await b(source)).current,version:'feature',body:'Updated README',files:[change.id]};
  await b('/api/projects',edit);
  const pr=pulls+'/'+(await b(pulls,request)).number;
  assert.equal((await b(pulls,request,409)).error,'openPull');
  const detail=await a(pr);
  assert.ok(detail.mergeable);
  assert.deepEqual(detail.changes,[{name:'src/app.js',status:'modified',before:asset.id,after:change.id}]);
  const merge={base:detail.base,head:detail.head,version:'3'};
  await c(pr+'/merge',merge,403);
  await b(pr+'/merge',merge,403);
  await a(pr+'/merge',{...merge,base:repo.release},409);
  await a(pr+'/merge',{...merge,version:'2'},409);
  const merged=await a(pr+'/merge',merge);
  await a(pr+'/merge',merge,409);
  await b(pr+'/state',{state:'open'},409);
  await f.restart();
  assert.equal((await a(pr)).state,'merged');
  const current=await a(url);
  assert.equal(current.release,merged.release);
  assert.equal(current.body,edit.body);
  assert.deepEqual(current.files.map(f=>f.id),[change.id,extra.id]);
  const old=await c(url+'?release='+repo.release);
  assert.equal(old.files[0].id,asset.id);
  assert.equal(old.body,sample.body);
  await b('/api/projects',{...edit,current:detail.head,version:'vNext',body:'New README'});
  const next=pulls+'/'+(await b(pulls,request)).number;
  const newer=await a(next);
  assert.deepEqual(newer.changes,[]);
  assert.ok(newer.mergeable);
  await a('/api/projects',{...sample,body:edit.body,current:merged.release,id:repo.id,files:[change.id,extra.id],version:'4'});
  assert.equal((await a(next)).mergeable,false);
  await a(next+'/merge',{base:newer.base,head:newer.head,version:'5'},409);
  await b(next+'/state',{state:'closed'});
  const newest=pulls+'/'+(await b(pulls,request)).number;
  const snapshot=await a(newest);
  await b('/api/projects',{...edit,current:snapshot.head,version:'vNext2',body:'Unreviewed'});
  await a(newest+'/merge',{base:snapshot.base,head:snapshot.head,version:'5'},409);
  await b(source+'/delete',{expected:(await b(source)).current});
  assert.equal((await a(newest)).source,null);
  assert.equal((await a(url)).forks,0);
  assert.equal((await c('/api/files/'+change.id)).toString(),'updated');
});
test('license restrictions and conflicting changes never replace current content',async t=>{
  const f=await fixture(t),a=f.client(),b=f.client();
  await a.register('Origin');await b.register('Contributor');
  const reserved=await a('/api/projects',{...sample,license:'reserved'});
  await b('/api/projects/'+reserved.id+'/fork',{},409);
  const repo=await a('/api/projects',sample),url='/api/projects/'+repo.id;
  const fork=await b(url+'/fork',{}),source='/api/projects/'+fork.id;
  await a('/api/projects',{...sample,id:repo.id,current:repo.release,version:'2',body:'Owner edit'});
  await b('/api/projects',{...sample,id:fork.id,current:(await b(source)).current,version:'2',body:'Contributor edit'});
  const pr=url+'/pulls/'+(await b(url+'/pulls',{title:'Two edits',source:fork.id})).number;
  const diff=await a(pr);
  assert.equal(diff.mergeable,false);
  await a(pr+'/merge',{base:diff.base,head:diff.head,version:'3'},409);
  assert.equal((await a(url)).body,'Owner edit');
});
test('HTTPS deployment cookie remains scoped to its configured subdirectory',async t=>{
  const dir=await mkdtemp(join(tmpdir(),'cg-scope-'));
  const origin='https://community.example.org';
  const {server}=createCommunity({dir,origin,basePath:'/community/'});
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  t.after(async()=>{server.close();await once(server,'close');await rm(dir,{recursive:true,force:true})});
  const {request}=await import('node:http');
  const cookie=await new Promise((resolve,reject)=>{
    const req=request({hostname:'127.0.0.1',port:server.address().port,path:'/api/register',method:'POST',
      headers:{host:new URL(origin).host,origin,'content-type':'application/json'}},res=>{
        res.resume();
        res.on('end',()=>resolve(res.headers['set-cookie']?.[0]));
      });
    req.on('error',reject);
    req.end(JSON.stringify({name:'Scoped',password:'temporary local password'}));
  });
  assert.match(cookie,/^__Secure-cgcommunity=/);
  assert.ok(cookie.includes('Path=/community/; HttpOnly; SameSite=Strict; Secure'));
});

test('attachment storage reserve leaves the community available when storage is low',async t=>{
  const f=await fixture(t,{reserveBytes:Number.MAX_SAFE_INTEGER});
  const member=f.client();
  await member.register('Example');
  assert.equal((await member('/api/files?name=demo',Buffer.from('demo'),507)).error,'storageFull');
  assert.equal(f.store().get('SELECT count(*) n FROM uploads').n,0);
  assert.equal((await member('/api/me')).user.name,'Example');
});
