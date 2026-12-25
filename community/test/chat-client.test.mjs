// Copyright 2026 codex go. SPDX-License-Identifier: Apache-2.0
import test from 'node:test';
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {runInNewContext} from 'node:vm';
import {setImmediate} from 'node:timers/promises';

const script=await readFile(new URL('../public/chat.js',import.meta.url),'utf8');
const message=(id,mine=false)=>({id,mine,created:id,author:'Reader',body:String(id)});
const history=[message(1),message(2),message(3)];

// Run the browser client with deterministic polling and short (40 px) rows.
// A single new row sits inside the normal 70 px live-follow threshold.
function room(){
  const listeners={},timers=new Set(),requests=[],storage=new Map();
  const on=(type,callback)=>{listeners[type]=callback};
  let els,rows;
  const document={
    hidden:false,addEventListener:on,
    createDocumentFragment(){return {children:[],append(el){this.children.push(el)}}},
    createElement(){return {
      querySelector(){return null},
      get offsetTop(){return rows.indexOf(this)*40},
      getBoundingClientRect(){return {bottom:this.offsetTop+40-els['scroll-room'].scrollTop}},
      remove(){rows.splice(rows.indexOf(this),1);delete els[this.id]}
    }}
  };
  const Notification={permission:'granted'};
  const page={
    window:{isSecureContext:true,addEventListener:on,Notification},document,navigator:{onLine:true,serviceWorker:{}},
    localStorage:{getItem:key=>storage.get(key),setItem:(key,value)=>storage.set(key,value)},
    Notification,AbortController,
    $(id){return els[id]},bind:on,epoch:0,state:{},labels:{},zh:false,
    back:()=>'',icon:()=>'',page:()=>'',esc:String,t:(_,en)=>en,
    setTimeout(fn){timers.add(fn);return fn},clearTimeout(fn){timers.delete(fn)},
    fetch(url,{signal}){
      return new Promise((resolve,reject)=>requests.push({url,signal,resolve,reject}));
    }
  };
  runInNewContext(script,page);
  function open(uid='a'){
    page.chatLeave();
    page.state.user={id:uid};
    rows=[];
    let top=0;
    els={
      main:{},'chat-text':{value:''},'send-chat':{},'chat-send':{firstElementChild:{}},'chat-count':{},
      'chat-status':{classList:{toggle(){}}},notify:{setAttribute(name,value){this[name]=value}},
      'room-empty':{},jump:{hidden:true},older:{},
      'room-list':{children:rows,get childElementCount(){return rows.length},
        append(fragment){for(const node of fragment.children){rows.push(node);els[node.id]=node}}},
      'scroll-room':{
        addEventListener:on,clientHeight:80,get scrollHeight(){return rows.length*40},
        get scrollTop(){return top},set scrollTop(value){top=Math.max(0,Math.min(value,this.scrollHeight-80))},
        getBoundingClientRect(){return {top:0}}
      }
    };
    page.chatSession('chat');
    page.chatRoom(++page.epoch);
  }
  open();
  return {
    open,storage,get notify(){return els.notify['aria-checked']},
    get unread(){return els.jump.hidden?0:parseInt(els.jump.textContent,10)},
    get top(){return els['scroll-room'].scrollTop},
    scroll(value){els['scroll-room'].scrollTop=value;listeners.scroll()},
    event(type,data){listeners[type](data)},
    hide(hidden){document.hidden=hidden;listeners.visibilitychange()},
    async poll(query,cursor,items=[],removed=[],more=false){
      if(!requests.length){
        assert.equal(timers.size,1,'one scheduled poll');
        const [run]=timers;timers.delete(run);run();
      }
      const request=requests.shift();
      assert.equal(request.url,'./api/chat'+query);
      if(cursor instanceof Error)request.reject(cursor);
      else request.resolve({ok:true,json:async()=>({user:page.state.user,cursor,items,removed,more})});
      await setImmediate();
      return request.signal.aborted;
    }
  };
}

test('hidden messages survive background scrolling, return and new live rows until the reader reaches the end',async()=>{
  const r=room();
  await r.poll('',3,history);
  assert.equal(r.notify,'false');
  assert.equal(r.unread,0);
  r.hide(true);
  await r.poll('?after=3&wait=20',4,[message(4)]);
  assert.equal(r.top,40);
  assert.equal(r.unread,1);
  r.scroll(Infinity);
  assert.equal(r.unread,1);
  r.hide(false);
  await r.poll('?after=4&wait=0',4);
  await r.poll('?after=4&wait=20',5,[message(5)]);
  assert.equal(r.unread,2);
  r.scroll(100);
  assert.equal(r.unread,2);
  r.scroll(Infinity);
  assert.equal(r.unread,0);
  await r.poll('?after=5&wait=20',6,[message(6)]);
  assert.equal(r.top,160);
  assert.equal(r.unread,0);
  assert.equal(r.storage.size,0);
});

test('a stale long poll cannot overwrite the foreground catch-up request',async()=>{
  const r=room();
  await r.poll('',3,history);
  r.hide(true);
  const stale=r.poll('?after=3&wait=20',4,[message(4)]);
  r.hide(false);
  assert.equal(await stale,true);
  await r.poll('?after=3&wait=0',4,[message(4)]);
  assert.equal(r.unread,1);
  r.event('jump');
  assert.equal(r.unread,0);
  assert.equal(r.top,80);
});

test('reconnect drains every page, excluding own messages, duplicates and withdrawals',async()=>{
  const r=room();
  await r.poll('',3,history);
  await r.poll('?after=3&wait=20',Error('offline'));
  r.event('online');
  await r.poll('?after=3&wait=0',4,[message(4,true)],[],true);
  assert.equal(r.unread,0);
  await r.poll('?after=4&wait=0',6,[message(4,true),message(5),message(6)]);
  assert.equal(r.unread,2);
  await r.poll('?after=6&wait=20',7,[message(6)],[5]);
  assert.equal(r.unread,1);
  await r.poll('?after=7&wait=20',8,[],[6]);
  assert.equal(r.unread,0);
});

test('restoring a cached page replays unread rows only for the same account',async()=>{
  const r=room();
  await r.poll('',3,history);
  r.hide(true);
  await r.poll('?after=3&wait=20',4,[message(4)]);
  r.event('pagehide',{persisted:true});
  r.hide(false);
  r.open();
  await r.poll('?before=4',5,history);
  await r.poll('?after=3&wait=0',5,[message(4),message(5)]);
  assert.equal(r.unread,2);
  r.storage.set('cg-chat-alerts-v1:a','on');
  r.event('storage',{key:'cg-chat-alerts-v1:a'});
  assert.equal(r.notify,'true');
  assert.equal(r.unread,2);
  r.event('pagehide',{persisted:true});
  r.open('b');
  await r.poll('',5,[...history,message(4),message(5)]);
  assert.equal(r.unread,0);
  assert.equal(r.notify,'false');
  assert.equal(r.storage.get('cg-chat-alerts-v1:a'),'on');
  r.open('a');
  await r.poll('',5,[...history,message(4),message(5)]);
  assert.equal(r.notify,'true');
  assert.equal(r.unread,0);
});
