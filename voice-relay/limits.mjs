import { DatabaseSync } from 'node:sqlite';
import { createHmac, randomBytes } from 'node:crypto';
import { mkdirSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';

export class RelayError extends Error {
  constructor(status,code){super(code);this.status=status;this.code=code}
}
export function reject(status,code){throw new RelayError(status,code)}
export function integer(value,fallback,max=1_000_000_000){
  if(value===undefined)return fallback;
  const n=Number(value);
  if(!Number.isSafeInteger(n)||n<1||n>max)throw Error('Invalid relay configuration');
  return n;
}
export function limits(env){
  const dir=env.VOICE_STATE_DIR||join(homedir(),'.codex-go-voice');
  const rates={
    global:integer(env.VOICE_GLOBAL_RPM,120),
    user:integer(env.VOICE_USER_RPM,12),
    auth:integer(env.VOICE_AUTH_RPM,240)
  };
  const quotas={
    asr:{global:integer(env.VOICE_GLOBAL_ASR_SECONDS,72000),user:integer(env.VOICE_USER_ASR_SECONDS,3600)},
    tts:{global:integer(env.VOICE_GLOBAL_TTS_UNITS,500000),user:integer(env.VOICE_USER_TTS_UNITS,24000)}
  };
  const concurrency=integer(env.VOICE_CONCURRENCY,8,50);
  const perUser=integer(env.VOICE_USER_CONCURRENCY,2,50);
  let active=0;
  const users=new Map();
  mkdirSync(dir,{recursive:true,mode:0o700});
  const db=new DatabaseSync(join(dir,'usage.sqlite'));
  db.exec('PRAGMA journal_mode=WAL; PRAGMA busy_timeout=3000;'+
    'CREATE TABLE IF NOT EXISTS config (id INTEGER PRIMARY KEY, salt BLOB NOT NULL);'+
    'CREATE TABLE IF NOT EXISTS usage (scope TEXT, slot INTEGER, subject TEXT, amount INTEGER NOT NULL, PRIMARY KEY(scope,slot,subject));');
  db.prepare('INSERT OR IGNORE INTO config VALUES (1,?)').run(randomBytes(32));
  const salt=db.prepare('SELECT salt FROM config WHERE id=1').get().salt;
  const lookup=db.prepare('SELECT amount FROM usage WHERE scope=? AND slot=? AND subject=?');
  const add=db.prepare('INSERT INTO usage VALUES (?,?,?,?) ON CONFLICT DO UPDATE SET amount=amount+excluded.amount');
  const expire=db.prepare("DELETE FROM usage WHERE (scope='rpm' AND slot<?) OR (scope!='rpm' AND slot<?)");
  let lastSweep=-1;
  function spend(scope,slot,subject,amount,limit){
    if((lookup.get(scope,slot,subject)?.amount||0)+amount>limit)reject(429,scope==='rpm'?'rate_limited':'daily_limit');
    add.run(scope,slot,subject,amount);
  }
  function reserve(fn){
    db.exec('BEGIN IMMEDIATE');
    try{fn();db.exec('COMMIT')}catch(e){db.exec('ROLLBACK');throw e}
  }
  return {
    identity:uid=>createHmac('sha256',salt).update(uid).digest('hex'),
    begin(){
      if(active>=concurrency)reject(429,'busy');
      const minute=Math.floor(Date.now()/60000);
      if(minute!==lastSweep){
        expire.run(minute-1,Math.floor(Date.now()/86400000));
        lastSweep=minute;
      }
      reserve(()=>spend('rpm',minute,'auth',1,rates.auth));
      active++;
    },
    enter(id){
      if((users.get(id)||0)>=perUser)reject(429,'busy');
      const minute=Math.floor(Date.now()/60000);
      reserve(()=>{
        spend('rpm',minute,'global',1,rates.global);
        spend('rpm',minute,id,1,rates.user);
      });
      users.set(id,(users.get(id)||0)+1);
    },
    charge(id,kind,amount){
      const day=Math.floor(Date.now()/86400000);
      reserve(()=>{
        spend(kind,day,'global',amount,quotas[kind].global);
        spend(kind,day,id,amount,quotas[kind].user);
      });
    },
    end(id){
      if(id){
        const n=users.get(id)-1;
        if(n>0)users.set(id,n);else users.delete(id);
      }
      active--;
    },
    close(){db.close()}
  };
}
