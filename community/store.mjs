import { DatabaseSync } from 'node:sqlite';
import { mkdirSync, statSync, unlinkSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { homedir } from 'node:os';
import { randomUUID } from 'node:crypto';

export const kinds = ['app', 'skill', 'workflow', 'tool', 'design', 'other'];
export const licenses = ['reserved','MIT','Apache-2.0','GPL-3.0','CC-BY-4.0','CC0-1.0'];
export const fail = (code, status=400) => { throw Object.assign(new Error(code),{status,code}) };
const field = (value, max, required=false) => {
  const s = typeof value === 'string' ? value.trim() : '';
  if ((required && !s) || s.length > max || s.includes('\0')) fail('invalid');
  return s;
};

export function openStore(options={}) {
  const dir=resolve(options.dir || process.env.COMMUNITY_DATA_DIR || join(homedir(),'.codex-go-community'));
  const external=options.files || process.env.COMMUNITY_FILES_DIR;
  if(external && !statSync(external).isDirectory()) throw Error('Missing COMMUNITY_FILES_DIR');
  const files=external ? resolve(external,'codex-go-community-files') : join(dir,'files');
  mkdirSync(dir,{recursive:true,mode:0o700});
  mkdirSync(files,{recursive:true,mode:0o700});
  const db=new DatabaseSync(join(dir,'community.sqlite'));
  db.exec(`
    PRAGMA journal_mode = WAL;
    PRAGMA foreign_keys = ON;
    PRAGMA busy_timeout = 5000;
    CREATE TABLE IF NOT EXISTS users(
      id TEXT PRIMARY KEY, name TEXT UNIQUE NOT NULL COLLATE NOCASE, salt TEXT NOT NULL,
      verifier TEXT NOT NULL, created INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS sessions(
      digest TEXT PRIMARY KEY, user TEXT NOT NULL REFERENCES users, expires INTEGER NOT NULL);
    CREATE TABLE IF NOT EXISTS projects(
      id TEXT PRIMARY KEY, owner TEXT NOT NULL REFERENCES users, current TEXT, draft TEXT, hidden INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS releases(
      id TEXT PRIMARY KEY, project TEXT NOT NULL REFERENCES projects ON DELETE CASCADE, title TEXT NOT NULL,
      summary TEXT NOT NULL, body TEXT NOT NULL, kind TEXT NOT NULL, tags TEXT NOT NULL, license TEXT NOT NULL,
      version TEXT NOT NULL, notes TEXT NOT NULL, updated INTEGER NOT NULL, published INTEGER);
    CREATE UNIQUE INDEX IF NOT EXISTS version_once ON releases(project,version COLLATE NOCASE) WHERE published IS NOT NULL;
    CREATE INDEX IF NOT EXISTS release_time ON releases(published);
    CREATE TABLE IF NOT EXISTS uploads(
      id TEXT PRIMARY KEY, owner TEXT NOT NULL REFERENCES users, name TEXT NOT NULL, size INTEGER NOT NULL,
      digest TEXT NOT NULL, created INTEGER NOT NULL, downloads INTEGER NOT NULL DEFAULT 0);
    CREATE TABLE IF NOT EXISTS attachments(
      release TEXT NOT NULL REFERENCES releases ON DELETE CASCADE, file TEXT NOT NULL REFERENCES uploads, PRIMARY KEY(release,file));
    CREATE INDEX IF NOT EXISTS file_attachments ON attachments(file);
    CREATE TABLE IF NOT EXISTS reactions(
      project TEXT NOT NULL REFERENCES projects ON DELETE CASCADE, user TEXT NOT NULL REFERENCES users,
      kind TEXT NOT NULL, PRIMARY KEY(project,user,kind));
    CREATE TABLE IF NOT EXISTS comments(
      id TEXT PRIMARY KEY, project TEXT NOT NULL REFERENCES projects ON DELETE CASCADE,
      author TEXT NOT NULL REFERENCES users, body TEXT NOT NULL, created INTEGER NOT NULL);
    CREATE INDEX IF NOT EXISTS discussion ON comments(project,created);
    CREATE TABLE IF NOT EXISTS reports(
      id TEXT PRIMARY KEY, project TEXT NOT NULL, comment TEXT NOT NULL, reporter TEXT NOT NULL REFERENCES users,
      reason TEXT NOT NULL, created INTEGER NOT NULL, resolved INTEGER,
      UNIQUE(project,comment,reporter));
    CREATE INDEX IF NOT EXISTS project_reactions ON reactions(project,kind);
    CREATE INDEX IF NOT EXISTS quota ON uploads(owner);
    CREATE TABLE IF NOT EXISTS forks(
      project TEXT PRIMARY KEY REFERENCES projects ON DELETE CASCADE,
      parent TEXT NOT NULL REFERENCES projects ON DELETE CASCADE,
      owner TEXT NOT NULL REFERENCES users, baseline TEXT NOT NULL REFERENCES releases ON DELETE CASCADE,
      UNIQUE(parent,owner));
    CREATE TABLE IF NOT EXISTS threads(
      project TEXT NOT NULL REFERENCES projects ON DELETE CASCADE, number INTEGER NOT NULL, kind TEXT NOT NULL,
      author TEXT NOT NULL REFERENCES users, title TEXT NOT NULL, body TEXT NOT NULL, state TEXT NOT NULL,
      created INTEGER NOT NULL, updated INTEGER NOT NULL, source TEXT, base TEXT, head TEXT, ancestor TEXT,
      merged TEXT, PRIMARY KEY(project,number));
    CREATE INDEX IF NOT EXISTS thread_activity ON threads(project,kind,state,updated DESC,number DESC);
    CREATE UNIQUE INDEX IF NOT EXISTS open_pull ON threads(project,source) WHERE state='open' AND kind='pulls';
    CREATE TABLE IF NOT EXISTS replies(
      id TEXT PRIMARY KEY, project TEXT NOT NULL, number INTEGER NOT NULL, author TEXT NOT NULL REFERENCES users,
      created INTEGER NOT NULL, body TEXT NOT NULL,
      FOREIGN KEY(project,number) REFERENCES threads(project,number) ON DELETE CASCADE);
    CREATE INDEX IF NOT EXISTS thread_replies ON replies(project,number,created);
    CREATE TABLE IF NOT EXISTS chat(
      id INTEGER PRIMARY KEY AUTOINCREMENT, author TEXT NOT NULL REFERENCES users,
      created INTEGER NOT NULL, body TEXT, nonce TEXT, removed INTEGER,
      UNIQUE(author,nonce));
    CREATE INDEX IF NOT EXISTS active_messages ON chat(id DESC) WHERE body IS NOT NULL;
    CREATE TABLE IF NOT EXISTS chat_reports(
      id TEXT PRIMARY KEY, message INTEGER NOT NULL REFERENCES chat ON DELETE CASCADE,
      reporter TEXT NOT NULL REFERENCES users, reason TEXT NOT NULL, created INTEGER NOT NULL, resolved INTEGER,
      UNIQUE(message,reporter));
    CREATE TABLE IF NOT EXISTS chat_mutes(user TEXT PRIMARY KEY REFERENCES users, created INTEGER NOT NULL);
  `);
  db.function('fold', {deterministic:true}, s=>String(s).normalize('NFKC').toLowerCase());
  const get=(sql,...args)=>db.prepare(sql).get(...args);
  const all=(sql,...args)=>db.prepare(sql).all(...args);
  const run=(sql,...args)=>db.prepare(sql).run(...args);
  function tx(fn){
    db.exec('BEGIN IMMEDIATE');
    try {const result=fn();db.exec('COMMIT');return result}
    catch(e){db.exec('ROLLBACK');throw e}
  }
  const visible=(id)=>get('SELECT * FROM projects WHERE id=? AND current IS NOT NULL AND hidden=0',id) || fail('notFound',404);
  const owned=(id,uid)=>get('SELECT * FROM projects WHERE id=? AND owner=? AND hidden=0',id,uid) || fail('notFound',404);
  const columns=`p.id,u.name AS author,r.id AS release,r.title,r.summary,r.kind,r.tags,r.version,r.license,r.updated,r.published,
    (SELECT count(*) FROM reactions WHERE project=p.id AND kind='like') likes,
    (SELECT count(*) FROM forks f JOIN projects branch ON f.project=branch.id WHERE f.parent=p.id AND branch.hidden=0) forks,
    (SELECT count(*) FROM threads WHERE project=p.id AND kind='issues' AND state='open') issues,
    (SELECT count(*) FROM threads WHERE project=p.id AND kind='pulls' AND state='open') pulls,
    (SELECT count(*) FROM reactions WHERE project=p.id AND kind='save') saves,
    (SELECT count(*) FROM comments WHERE project=p.id) discussion,
    (SELECT count(*) FROM attachments WHERE release=r.id) fileCount,
    EXISTS (SELECT 1 FROM reactions WHERE project=p.id AND kind='like' AND user=?) liked,
    EXISTS (SELECT 1 FROM reactions WHERE project=p.id AND kind='save' AND user=?) saved,
    p.owner=? mine`;
  function list(q,uid){
    const tab=q.get('tab')||'discover',draft=tab==='drafts';
    const terms=['p.hidden=0'], args=[uid,uid,uid];
    if(['drafts','mine','saved','starred'].includes(tab) && !uid)fail('signIn',401);
    if(draft||tab==='mine'){terms.push('p.owner=?');args.push(uid)}
    if(tab==='saved'){terms.push("EXISTS(SELECT 1 FROM reactions WHERE project=p.id AND kind='save' AND user=?)");args.push(uid)}
    if(tab==='starred'){terms.push("EXISTS(SELECT 1 FROM reactions WHERE project=p.id AND kind='like' AND user=?)");args.push(uid)}
    if(q.get('kind')){terms.push('r.kind=?');args.push(q.get('kind'))}
    if(q.get('author')){terms.push('u.name=?');args.push(q.get('author'))}
    for(const word of field(q.get('q'),120).split(/\s+/).filter(Boolean).slice(0,8)){
      terms.push("instr(fold(r.title||' '||r.summary||' '||r.tags||' '||u.name),fold(?))>0");args.push(word);
    }
    const offset=Math.max(0,parseInt(q.get('offset'),10)||0);
    const rows=all(`SELECT ${columns} FROM projects p JOIN users u ON u.id=p.owner
      JOIN releases r ON r.id=${draft?'p.draft':'p.current'} WHERE ${terms.join(' AND ')}
      ORDER BY ${tab==='discover'?'likes DESC,saves DESC,discussion DESC,':''} r.updated DESC,p.id LIMIT 21 OFFSET ?`,...args,offset);
    return {items:rows.slice(0,20),more:rows.length>20};
  }
  function detail(id,uid,{draft=false,release=null}={}){
    const p=draft?owned(id,uid):visible(id);
    const row=get(`SELECT ${columns},r.body,r.notes FROM projects p JOIN users u ON u.id=p.owner
      JOIN releases r ON r.project=p.id WHERE p.id=? AND r.id=? AND (r.published IS NOT NULL OR (p.owner=? AND p.draft=r.id))`,
      uid,uid,uid,id,draft?p.draft:(release||p.current),uid);
    if(!row || (!draft&&!row.published))fail('notFound',404);
    row.current=p.current;
    row.parent=get(`SELECT p.id,u.name AS author,r.title FROM forks f JOIN projects p ON p.id=f.parent
      JOIN users u ON u.id=p.owner JOIN releases r ON r.id=p.current WHERE f.project=? AND p.hidden=0`,id)??null;
    row.myFork=get(`SELECT f.project AS id FROM forks f JOIN projects p ON f.project=p.id
      WHERE f.parent=? AND f.owner=? AND p.hidden=0`,id,uid)?.id??null;
    if(row.mine)row.draft=p.draft;
    row.files=all(`SELECT f.id,f.name,f.size,f.digest,f.downloads FROM uploads f JOIN attachments a ON a.file=f.id WHERE a.release=? ORDER BY a.rowid`,row.release);
    row.versions=all('SELECT id,version,published FROM releases WHERE project=? AND published IS NOT NULL ORDER BY published DESC,rowid DESC',id);
    row.comments=draft?[]:comments(id,uid,0);
    return row;
  }
  function comments(id,uid,offset){
    visible(id);
    return all(`SELECT c.id,u.name AS author,c.body,c.created,c.author=? mine FROM comments c JOIN users u ON u.id=c.author
      WHERE c.project=? ORDER BY c.created DESC,c.rowid DESC LIMIT 50 OFFSET ?`,uid,id,offset);
  }
  function save(input,uid){
    const publish=input.publish===true;
    const values=[field(input.title,90,true),field(input.summary,240,publish),field(input.body,40000),
      field(input.kind,20,true),field(input.tags,120),field(input.license,32,true),field(input.version,40,publish),field(input.notes,5000)];
    if(!kinds.includes(values[3])||!licenses.includes(values[5]))fail('invalid');
    const ids=input.files;
    if(!Array.isArray(ids)||ids.length>100||ids.some(id=>typeof id!=='string')||new Set(ids).size!==ids.length)fail('invalid');
    if(publish && !ids.length && !values[2])fail('content');
    if(input.id && typeof input.id!=='string')fail('invalid');
    const id=input.id || randomUUID(),rid=randomUUID(),now=Date.now();
    tx(()=>{
      if(!input.id)run('INSERT INTO projects(id,owner) VALUES (?,?)',id,uid);
      const p=owned(id,uid);
      if(p.current!==(input.current??null)||p.draft!==(input.draft??null))fail('conflict',409);
      if(publish && get('SELECT 1 FROM releases WHERE project=? AND published IS NOT NULL AND version=? COLLATE NOCASE',id,values[6]))fail('versionUsed',409);
      run('INSERT INTO releases VALUES(?,?,?,?,?,?,?,?,?,?,?,?)',rid,id,...values,now,publish?now:null);
      const paths=new Set();
      for(const file of ids){
        // A fork or merged release may retain files already attached to this project.
        // Knowing a foreign upload UUID never grants attachment rights.
        const record=get(`SELECT name FROM uploads WHERE id=? AND (owner=? OR EXISTS(
          SELECT 1 FROM attachments a JOIN releases r ON a.release=r.id
          WHERE a.file=uploads.id AND r.project=? AND r.published IS NOT NULL))`,file,uid,id);
        if(!record)fail('fileMissing',404);
        if(paths.has(record.name))fail('duplicatePath',409);
        paths.add(record.name);
        run('INSERT INTO attachments VALUES(?,?)',rid,file);
      }
      for(const path of paths){
        for(let i=path.indexOf('/');i>=0;i=path.indexOf('/',i+1)){
          if(paths.has(path.slice(0,i)))fail('duplicatePath',409);
        }
      }
      if(p.draft)run('DELETE FROM releases WHERE id=?',p.draft);
      if(publish)run('UPDATE projects SET current=?,draft=NULL WHERE id=?',rid,id);
      else run('UPDATE projects SET draft=? WHERE id=?',rid,id);
    });
    return {id,release:rid,published:publish};
  }
  function remove(id,uid,draft,expected){
    tx(()=>{
      const p=owned(id,uid);
      if(!expected || expected!==(draft?p.draft:p.current))fail('conflict',409);
      if(!draft && p.draft)fail('hasDraft',409);
      if(!draft || !p.current)run('DELETE FROM projects WHERE id=?',id);
      else{
        run('UPDATE projects SET draft=NULL WHERE id=?',id);
        run('DELETE FROM releases WHERE id=?',p.draft);
      }
    });
  }
  function clean(){
    const now=Date.now();
    run('DELETE FROM sessions WHERE expires<=?',now);
    for(const {id} of all('SELECT id FROM uploads WHERE created<? AND NOT EXISTS (SELECT 1 FROM attachments WHERE file=uploads.id)',now-86400000)){
      try{unlinkSync(join(files,id))}catch(e){if(e.code!=='ENOENT')continue}
      run('DELETE FROM uploads WHERE id=?',id);
    }
  }
  function removeMessage(id,owner=null){
    tx(()=>{
      const message=get('SELECT author FROM chat WHERE id=? AND body IS NOT NULL',id);
      if(!message || (owner!==null && message.author!==owner)) fail('notFound',404);
      // Keep the original nonce for idempotency. A new sequence number lets
      // connected readers retract older messages without loading history.
      run('UPDATE chat SET body=NULL WHERE id=?',id);
      run('INSERT INTO chat(author,created,removed) VALUES(?,?,?)',message.author,Date.now(),id);
    });
  }
  return {dir,files,db,get,all,run,tx,visible,owned,list,detail,save,comments,remove,clean,removeMessage};
}
