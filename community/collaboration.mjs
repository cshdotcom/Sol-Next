// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import {randomUUID} from 'node:crypto';
import {fail} from './store.mjs';

const text=(value,max,required=true)=>{
  if(typeof value!=='string'||value.length>max||value.includes('\0')||(required&&!value.trim()))fail('invalid');
  return value.trim();
};
const integer=(value,min=0,max=Number.MAX_SAFE_INTEGER)=>{
  const n=Number(value);
  if(!/^\d+$/.test(String(value))||!Number.isSafeInteger(n)||n<min||n>max)fail('invalid');
  return n;
};
const pageSize=50;
const messageFields='m.id,u.name AS author,m.author=? AS mine,m.body,m.created';
const messageFrom=' FROM chat m JOIN users u ON u.id=m.author ';

// A single process owns the SQLite WAL. Waiters hold no transaction, read cursor
// or queued message bodies. Every wake rechecks both the session and the cursor.
export function createRoom(db,rate){
  const listeners=new Set();
  const wake=()=>{for(const finish of listeners)finish()};
  const waitForMessage=(res,seconds)=>new Promise(resolve=>{
    if(listeners.size>=1500)fail('rate',429);
    function finish(){
      clearTimeout(timer);
      listeners.delete(finish);
      res.off('close',finish);
      resolve();
    }
    const timer=setTimeout(finish,seconds*1000);
    listeners.add(finish);
    res.once('close',finish);
    if(res.destroyed)finish();
  });
  function page(user,after,before){
    const uid=user?.id??null;
    if(after!==null){
      const rows=db.all(`SELECT ${messageFields},m.removed${messageFrom}
        WHERE m.id>? AND (m.body IS NOT NULL OR m.removed IS NOT NULL) ORDER BY m.id LIMIT ?`,uid,after,pageSize+1);
      const more=rows.length>pageSize;
      if(more)rows.pop();
      const items=[],removed=[];
      for(const {removed:target,...row} of rows){
        if(target!==null)removed.push(target);else items.push(row);
      }
      return {user,items,removed,cursor:rows.at(-1)?.id??after,more};
    }
    const cursor=db.get('SELECT coalesce(max(id),0) AS id FROM chat').id;
    const items=db.all(`SELECT ${messageFields}${messageFrom}
      WHERE m.body IS NOT NULL AND m.id<? ORDER BY m.id DESC LIMIT ?`,uid,before??Number.MAX_SAFE_INTEGER,pageSize+1);
    const more=items.length>pageSize;
    if(more)items.pop();
    return {user,items:items.reverse(),removed:[],cursor,more};
  }
  async function read(q,session,res){
    if(q.has('after')&&q.has('before'))fail('invalid');
    const after=q.has('after')?integer(q.get('after')):null;
    const before=q.has('before')?integer(q.get('before'),1):null;
    const wait=integer(q.get('wait')??0,0,25);
    const current=page(session(),after,before);
    if(after===null||!wait||current.cursor!==after||res.destroyed)return current;
    await waitForMessage(res,wait);
    if(!res.destroyed)return page(session(),after,null);
  }
  function write(action,input,uid){
    if(action==='remove'){
      db.removeMessage(integer(input.id,1),uid);
      wake();
      return {ok:true};
    }
    if(action==='report'){
      const id=integer(input.id,1);
      if(!db.get('SELECT 1 FROM chat WHERE id=? AND body IS NOT NULL',id))fail('notFound',404);
      rate(uid+'report',20);
      db.run(`INSERT INTO chat_reports VALUES(?,?,?,?,?,NULL)
        ON CONFLICT(message,reporter) DO UPDATE SET reason=excluded.reason,created=excluded.created,resolved=NULL`,
        randomUUID(),id,uid,text(input.reason,1000),Date.now());
      return {ok:true};
    }
    const body=text(input.body,2000),nonce=text(input.nonce,80);
    if(!/^[A-Za-z0-9_-]{8,80}$/.test(nonce))fail('invalid');
    const row=()=>db.get(`SELECT ${messageFields}${messageFrom} WHERE m.author=? AND m.nonce=?`,uid,uid,nonce);
    const prior=row();
    if(prior){
      if(prior.body!==body)fail('conflict',409);
      return prior;
    }
    if(db.get('SELECT 1 FROM chat_mutes WHERE user=?',uid))fail('forbidden',403);
    rate(uid+'room',30);
    db.run('INSERT INTO chat(author,created,body,nonce) VALUES(?,?,?,?)',uid,Date.now(),body,nonce);
    wake();
    return row();
  }
  return {read,write,wake};
}

function release(db,id){
  const row=db.get('SELECT * FROM releases WHERE id=? AND published IS NOT NULL',id);
  if(!row)fail('notFound',404);
  const files=db.all(`SELECT u.id,u.name,u.digest FROM uploads u JOIN attachments a ON u.id=a.file
    WHERE a.release=? ORDER BY a.rowid`,id);
  row.files=new Map(files.map(item=>[item.name,item]));
  if(files.length!==row.files.size)fail('duplicatePath',409);
  return row;
}

function publish(db,id,base,body,files,version,notes){
  const rid=randomUUID(),now=Date.now();
  if(db.get('SELECT 1 FROM releases WHERE project=? AND version=? COLLATE NOCASE AND published IS NOT NULL',id,version))fail('versionUsed',409);
  db.run('INSERT INTO releases VALUES(?,?,?,?,?,?,?,?,?,?,?,?)',
    rid,id,base.title,base.summary,body,base.kind,base.tags,base.license,version,notes,now,now);
  for(const file of files.values())db.run('INSERT INTO attachments VALUES(?,?)',rid,file.id);
  db.run('UPDATE projects SET current=? WHERE id=?',rid,id);
  return rid;
}

export function fork(db,id,uid){
  return db.tx(()=>{
    const parent=db.visible(id);
    if(parent.owner===uid)fail('forbidden',403);
    const existing=db.get('SELECT project FROM forks WHERE parent=? AND owner=?',id,uid);
    if(existing)return {id:db.visible(existing.project).id};
    const source=release(db,parent.current);
    if(source.license==='reserved')fail('incompatibleLicense',409);
    const branch=randomUUID();
    db.run('INSERT INTO projects(id,owner) VALUES(?,?)',branch,uid);
    publish(db,branch,source,source.body,source.files,source.version,source.notes);
    db.run('INSERT INTO forks VALUES(?,?,?,?)',branch,id,uid,source.id);
    return {id:branch};
  });
}

function compare(db,ancestor,target,source){
  const common=release(db,ancestor),base=release(db,target),head=release(db,source);
  const files=new Map(base.files),changes=[];
  let conflict=false;
  for(const name of new Set([...common.files.keys(),...head.files.keys()])){
    const original=common.files.get(name),before=base.files.get(name),after=head.files.get(name);
    if(original?.digest===after?.digest||before?.digest===after?.digest)continue;
    if(original?.digest!==before?.digest)conflict=true;
    changes.push({name,status:!after?'removed':!before?'added':'modified',before:before?.id??null,after:after?.id??null});
    if(after)files.set(name,after);else files.delete(name);
  }
  const body=head.body!==common.body?head.body:base.body;
  if(body!==base.body&&base.body!==common.body)conflict=true;
  if(files.size>100||(!body&&!files.size))conflict=true;
  for(const path of files.keys()){
    for(let i=path.indexOf('/');i>=0;i=path.indexOf('/',i+1)){
      if(files.has(path.slice(0,i)))conflict=true;
    }
  }
  const incompatible=base.license==='reserved'||base.license!==head.license||base.license!==common.license;
  return {base,head,body,files,changes,conflict,incompatible,changed:Boolean(changes.length||body!==base.body)};
}

const threadFields=`SELECT t.number,t.title,t.body,u.name AS author,t.author=? AS mine,t.created,t.updated,t.state,
  (SELECT count(*) FROM replies WHERE project=t.project AND number=t.number) AS comments
  FROM threads t JOIN users u ON t.author=u.id WHERE t.project=? AND t.kind=?`;
const openRequest=(db,id,source)=>db.get("SELECT 1 FROM threads WHERE project=? AND kind='pulls' AND source=? AND state='open'",id,source);

function sourceDetails(db,t){
  return db.get(`SELECT p.id,u.name AS author,r.title,p.current FROM projects p JOIN users u ON p.owner=u.id
    JOIN releases r ON r.id=p.current JOIN forks f ON f.project=p.id
    WHERE p.id=? AND p.hidden=0 AND f.parent=?`,t.source,t.project);
}

export function threads(db,uid,id,kind,num,q){
  const target=db.visible(id);
  if(!num){
    const state=q.get('state')||'open',offset=integer(q.get('offset')??0,0,10000000);
    if(!['open','merged','closed'].includes(state))fail('invalid');
    const items=db.all(threadFields+` AND t.state=? ORDER BY t.updated DESC,t.number DESC LIMIT 21 OFFSET ?`,uid,id,kind,state,offset);
    return {items:items.slice(0,20),more:items.length>20};
  }
  const number=integer(num,1);
  const item=db.get(threadFields+' AND t.number=?',uid,id,kind,number);
  if(!item)fail('notFound',404);
  const offset=integer(q.get('offset')??0,0,10000000);
  item.replies=db.all(`SELECT u.name AS author,r.author=? AS mine,r.body,r.created,r.id FROM replies r
    JOIN users u ON u.id=r.author WHERE r.project=? AND r.number=? ORDER BY r.created,r.rowid LIMIT 100 OFFSET ?`,uid,id,number,offset);
  if(kind==='pulls'){
    const t=db.get('SELECT * FROM threads WHERE project=? AND number=?',id,number);
    const source=sourceDetails(db,t);
    Object.assign(item,{source:source??null,base:t.base,head:t.head,merged:t.merged,
      mergeable:false,changes:[],oldBody:'',newBody:''});
    if(source){
      const diff=compare(db,t.ancestor,t.base,t.head);
      item.changes=diff.changes;
      item.oldBody=diff.base.body;
      item.newBody=diff.body;
      item.mergeable=t.state==='open'&&target.current===t.base&&!target.draft&&source.current===t.head&&
        !diff.conflict&&!diff.incompatible&&diff.changed;
    }
  }
  return item;
}

export function updateThread(db,uid,id,kind,num,action,input){
  return db.tx(()=>{
    const target=db.visible(id),now=Date.now();
    if(!num){
      const title=text(input.title,160),body=text(input.body??'',10000,false);
      const number=db.get('SELECT coalesce(max(number),0)+1 AS n FROM threads WHERE project=?',id).n;
      let source=null,base=null,head=null,ancestor=null;
      if(kind==='pulls'){
        source=text(input.source,36);
        const branch=db.get(`SELECT f.baseline,p.current FROM forks f JOIN projects p ON p.id=f.project
          WHERE f.parent=? AND f.project=? AND p.owner=? AND p.hidden=0`,id,source,uid);
        if(!branch)fail('notFound',404);
        if(openRequest(db,id,source))fail('openPull',409);
        base=target.current;
        head=branch.current;
        ancestor=branch.baseline;
        const diff=compare(db,ancestor,base,head);
        if(diff.incompatible)fail('incompatibleLicense',409);
        if(!diff.changed)fail('noChanges',409);
      }
      db.run(`INSERT INTO threads VALUES(?,?,?,?,?,?,'open',?,?,?,?,?,?,NULL)`,
        id,number,kind,uid,title,body,now,now,source,base,head,ancestor);
      return {number};
    }
    const number=integer(num,1);
    const t=db.get('SELECT * FROM threads WHERE project=? AND number=? AND kind=?',id,number,kind);
    if(!t)fail('notFound',404);
    if(action==='comments'){
      db.run('INSERT INTO replies VALUES(?,?,?,?,?,?)',randomUUID(),id,number,uid,now,text(input.body,3000));
      db.run('UPDATE threads SET updated=? WHERE project=? AND number=?',now,id,number);
      return {ok:true};
    }
    if(action==='state'){
      if(uid!==target.owner&&uid!==t.author)fail('forbidden',403);
      if(!['open','closed'].includes(input.state))fail('invalid');
      if(t.state==='merged')fail('conflict',409);
      if(kind==='pulls'&&input.state==='open'&&t.state!=='open'){
        if(!sourceDetails(db,t))fail('notFound',404);
        if(openRequest(db,id,t.source))fail('openPull',409);
        if(db.get('SELECT baseline FROM forks WHERE project=?',t.source).baseline!==t.ancestor)fail('conflict',409);
      }
      db.run('UPDATE threads SET state=?,updated=? WHERE project=? AND number=?',input.state,now,id,number);
      return {ok:true};
    }
    if(action!=='merge'||kind!=='pulls')fail('notFound',404);
    if(target.owner!==uid)fail('forbidden',403);
    const source=sourceDetails(db,t);
    if(target.draft)fail('hasDraft',409);
    if(t.state!=='open'||!source||target.current!==t.base||source.current!==t.head||
       input.base!==t.base||input.head!==t.head)fail('conflict',409);
    const diff=compare(db,t.ancestor,t.base,t.head);
    if(diff.incompatible)fail('incompatibleLicense',409);
    if(diff.conflict||!diff.changed)fail('conflict',409);
    const merged=publish(db,id,diff.base,diff.body,diff.files,text(input.version,40),
      `Merge #${number} by @${source.author} · ${t.title}`);
    db.run("UPDATE threads SET state='merged',updated=?,merged=? WHERE project=? AND number=?",now,merged,id,number);
    // Track what this fork last contributed. A subsequent PR must not undo
    // unrelated updates to the parent that have never existed on the fork.
    db.run('UPDATE forks SET baseline=? WHERE project=?',t.head,t.source);
    return {ok:true,id,release:merged};
  });
}
