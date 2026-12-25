'use strict';

function repoURL(id,tab='code',options={}){
  return page('project',{id,...(tab==='code'?{}:{tab}),...options});
}

function exploreAside(items){
  const topics=[...new Set(items.filter(item=>item.published).flatMap(item=>item.tags.split(/[,\s，]+/).filter(Boolean)))].slice(0,12);
  return `<aside class="sidebar">
    <section class="chat-card"><h3>${icon('globe')} ${labels.chat}</h3>
      <p>${t('和世界各地的开发者聊代码、工具与最新项目。','Meet developers around the world. Share questions, code, and releases.')}</p>
      <a class="button" href="#chat">${t('进入聊天室','Join global chat')} ${icon('forward')}</a>
    </section>
    <section><h3>${t('按类别浏览','Explore categories')}</h3>
      <div class="categories">${state.kinds.map(k=>`<a href="${page('discover',{kind:k})}"><i class="dot ${esc(k)}"></i>${labels[k]}</a>`).join('')}</div>
    </section>
    ${topics.length?`<section><h3>${t('热门话题','Popular topics')}</h3><div class="tags">${topics.map(tag=>`<a class="pill tag" href="${page('discover',{q:tag})}">${esc(tag)}</a>`).join('')}</div></section>`:''}
    <section class="hint">${icon('lock')} ${t('草稿和收藏仅自己可见。公开发布前，请移除密钥和个人信息。','Drafts and bookmarks are private. Remove credentials and personal data before publishing.')}</section>
  </aside>`;
}

// A small Markdown subset. Construct every tag here, escape user text and never load remote embeds.
function markdown(source){
  const output=[],lines=source.replace(/\r\n?/g,'\n').split('\n');
  const inline=text=>text.split(/(`[^`\n]+`|\*\*[^*\n]+\*\*|\[[^\]\n]{1,240}\]\(https?:\/\/[^\s)]+\))/i).map((part,i)=>{
    if(i%2===0)return esc(part);
    if(part[0]==='`')return '<code>'+esc(part.slice(1,-1))+'</code>';
    if(part.startsWith('**'))return '<strong>'+esc(part.slice(2,-2))+'</strong>';
    const split=part.indexOf('](');
    try{
      const url=new URL(part.slice(split+2,-1));
      if(!['http:','https:'].includes(url.protocol)||url.username||url.password)return esc(part);
      return `<a href="${esc(url.href)}" rel="noopener noreferrer nofollow ugc" target="_blank">${esc(part.slice(1,split))}</a>`;
    }catch{return esc(part)}
  }).join('');
  const cells=line=>line.trim().replace(/^\||\|$/g,'').split('|').map(cell=>cell.trim());
  for(let i=0;i<lines.length;i++){
    const line=lines[i];
    if(!line.trim())continue;
    if(/^```/.test(line)){
      const block=[];
      while(++i<lines.length&&!/^```/.test(lines[i]))block.push(lines[i]);
      output.push('<pre><code>'+esc(block.join('\n'))+'</code></pre>');
      continue;
    }
    if(line.includes('|')&&lines[i+1]?.includes('|')&&cells(lines[i+1]).every(cell=>/^:?-{2,}:?$/.test(cell))){
      const headers=cells(line).map(c=>'<th>'+inline(c)+'</th>').join(''),rows=[];
      i++;
      while(lines[i+1]?.includes('|'))rows.push('<tr>'+cells(lines[++i]).map(c=>'<td>'+inline(c)+'</td>').join('')+'</tr>');
      output.push(`<div class="table"><table><thead><tr>${headers}</tr></thead><tbody>${rows.join('')}</tbody></table></div>`);
      continue;
    }
    const heading=line.match(/^(#{1,6})\s+(.+)$/);
    if(heading){
      const level=Math.min(heading[1].length+1,6);
      output.push(`<h${level}>${inline(heading[2])}</h${level}>`);
      continue;
    }
    if(/^(-{3,}|\*{3,})$/.test(line)){output.push('<hr>');continue}
    if(/^>/.test(line)){output.push('<blockquote>'+inline(line.slice(1).trimStart())+'</blockquote>');continue}
    if(/^[-*+]\s+/.test(line)||/^\d+\.\s+/.test(line)){
      const ordered=/^\d/.test(line),list=ordered?'ol':'ul',pattern=ordered?/^\d+\.\s+/:/^[-*+]\s+/;
      const items=[];
      do{items.push('<li>'+inline(lines[i].replace(pattern,''))+'</li>')}while(pattern.test(lines[i+1]||'')&&++i);
      output.push(`<${list}>${items.join('')}</${list}>`);
      continue;
    }
    output.push('<p>'+inline(line)+'</p>');
  }
  return output.join('');
}

const langPalette={
  kt:['Kotlin','lc-kt'],kts:['Kotlin','lc-kt'],java:['Java','lc-java'],
  ts:['TypeScript','lc-ts'],tsx:['TypeScript','lc-ts'],js:['JavaScript','lc-js'],mjs:['JavaScript','lc-js'],cjs:['JavaScript','lc-js'],
  py:['Python','lc-py'],rs:['Rust','lc-rs'],go:['Go','lc-go'],swift:['Swift','lc-swift'],
  sh:['Shell','lc-sh'],html:['HTML','lc-html'],css:['CSS','lc-css'],md:['Markdown','lc-md'],json:['JSON','lc-json']
};

function languageBreakdown(r){
  const files=browsableFiles(r);
  const totals=new Map();
  let sum=0;
  for(const f of files){
    const ext=f.name.includes('.')?f.name.split('.').pop().toLowerCase():'';
    const entry=langPalette[ext]||[labels[r.kind]||'Other','lc-other'];
    const bytes=Math.max(1,f.size||1);
    const prev=totals.get(entry[0])||{cls:entry[1],bytes:0};
    prev.bytes+=bytes;
    totals.set(entry[0],prev);
    sum+=bytes;
  }
  if(!sum)return '';
  const ranked=[...totals.entries()].sort((a,b)=>b[1].bytes-a[1].bytes).slice(0,5);
  return `<section><h3>${t('语言构成','Languages')}</h3>
    <div class="lang-bar">${ranked.map(([,v])=>{
      const pct=Math.max(1,Math.min(100,Math.round(v.bytes/sum*100)));
      return `<span class="${v.cls} lp-${pct}"></span>`;
    }).join('')}</div>
    <div class="lang-legend">${ranked.map(([name,v])=>`<span><i class="dot ${v.cls}"></i><b>${esc(name)}</b> ${(v.bytes/sum*100).toFixed(1)}%</span>`).join('')}</div>
  </section>`;
}

function repoAside(r){
  return `<aside class="sidebar">
    <section><h3>${t('关于','About')}</h3><p>${esc(r.summary||t('暂无简介','No description, website, or topics provided.'))}</p>${tags(r)}
      <div class="stack small meta-links">
        ${r.body?`<a href="${repoURL(r.id,'code',{release:r.release,file:'readme'})}">${icon('mine')} README</a>`:''}
        <span>${icon('lock')} ${esc(labels[r.license]||r.license)}</span>
        <span>${icon('like')} <b id="likes-count">${r.likes}</b> ${t('stars','stars')}</span>
        <span>${icon('fork')} <b>${r.forks??0}</b> ${t('forks','forks')}</span>
        <a href="${repoURL(r.id,'discussion')}">${icon('chat')} <b>${r.discussion}</b> ${t('discussions','discussions')}</a>
      </div>
    </section>
    <section><h3><a href="${repoURL(r.id,'releases')}">${labels.releases}</a> <span class="count">${r.versions.length}</span></h3>
      <p class="rel-latest-row"><a href="${repoURL(r.id,'releases')}" class="rel-ver-link">${icon('releases')} ${esc(r.versions[0].version)}</a> <span class="pill latest">${labels.latest}</span></p>
      <time>${t('发布于 ','on ')}${date(r.versions[0].published)}</time>
      ${r.versions.length>1?`<p class="rel-more"><a href="${repoURL(r.id,'releases')}">+ ${r.versions.length-1} ${t('个历史版本','releases')}</a></p>`:''}
    </section>
    ${languageBreakdown(r)}
    <section class="hint">${t('附件由用户上传，未经安全扫描。请先核实来源。','User uploads are unscanned. Verify their source before opening.')}</section>
    ${r.mine&&r.release===r.current?`<section><button class="quiet danger" id="remove">${t('删除仓库','Delete repository')}</button></section>`:''}
  </aside>`;
}

function browsableFiles(r){
  if(!r.body||r.files.some(f=>f.name.toLowerCase()==='readme.md'))return r.files;
  return [...r.files,{name:'README.md',id:'readme',size:new TextEncoder().encode(r.body).length}];
}

function fileTree(r,dir,link){
  const folders=new Set(),files=[];
  for(const file of browsableFiles(r)){
    if(!file.name.startsWith(dir))continue;
    const leaf=file.name.slice(dir.length);
    if(leaf.includes('/'))folders.add(leaf.slice(0,leaf.indexOf('/')+1));
    else files.push({...file,leaf});
  }
  const row=(folder,name,url,extra)=>`<div class="tree-row">
    <a href="${url}" class="${folder?'folder':''}">${icon(folder?'folder':'file')}<bdi>${esc(name)}</bdi></a>
    <span class="hint">${extra}</span></div>`;
  const entries=[];
  if(dir)entries.push(row(true,'..',link({dir:dir.slice(0,-1).split('/').slice(0,-1).map(s=>s+'/').join('')}),''));
  for(const folder of [...folders].sort())entries.push(row(true,folder.slice(0,-1),link({dir:dir+folder}),''));
  for(const file of files.sort((a,b)=>a.leaf.localeCompare(b.leaf))){
    const download=file.id==='readme'?'':`<a class="quiet" aria-label="${t('下载','Download')} ${esc(file.leaf)}" href="./api/files/${file.id}" download="${esc(file.leaf)}">${icon('download')}</a>`;
    entries.push(row(false,file.leaf,link({file:file.id}),size(file.size)+download));
  }
  return `<div class="box file-tree"><div class="section">
    <div class="commit-meta">${avatarChip(r.author)}<b>${esc(r.author)}</b><span class="commit-msg">${esc(r.notes?.split('\n')[0]||r.version)}</span></div>
    <div class="commit-right"><time>${date(r.published)}</time><a href="${repoURL(r.id,'releases',{release:r.release})}">${icon('latest')} ${r.versions.length} ${t('个版本','releases')}</a></div>
  </div>${entries.join('')}</div>`;
}

function releaseChanges(base,head) {
  const previous=new Map(base.files.map(f=>[f.name,f]));
  const current=new Map(head.files.map(f=>[f.name,f]));
  const changes=[];
  for(const name of [...new Set([...previous.keys(),...current.keys()])].sort()){
    const a=previous.get(name),b=current.get(name);
    if(a?.digest===b?.digest)continue;
    changes.push({name,status:!a?'added':!b?'removed':'modified',before:a?.id,after:b?.id});
  }
  return {changes,oldBody:base.body,newBody:head.body};
}

async function compareReleases(r,baseId,ticket){
  if(!r.versions.some(v=>v.id===baseId))throw Error('notFound');
  const base=await api(project(r.id)+'?release='+encodeURIComponent(baseId));
  if(ticket!==epoch)return;
  const comparison=releaseChanges(base,r);
  const count=comparison.changes.length+Number(base.body!==r.body);
  const versions=(id,what,selected)=>`<label>${what}<select id="${id}" class="wide">${r.versions.map(v=>`<option value="${v.id}" ${v.id===selected?'selected':''}>${esc(v.version)}</option>`).join('')}</select></label>`;
  const url=(from,to)=>repoURL(r.id,'releases',{base:from,release:to});
  $('repo-content').innerHTML=`<div class="between wide-mobile"><h2>${icon('diff')} ${t('比较版本','Comparing changes')}</h2>
    <a class="button" href="${repoURL(r.id,'releases',{release:r.release})}">${labels.releases}</a></div>
    <div class="box pad compare-select">
    ${versions('base',t('base','base'),base.release)}
    <a class="button" href="${url(r.release,base.release)}" aria-label="${t('交换版本','Swap versions')}">⇄</a>
    ${versions('head',t('compare','compare'),r.release)}</div>
    <h3>${count?`${t('共 ','Showing ')}${count}${t(' 个变更文件',' changed files')}`:t('两个版本的文件和 README 完全相同。','There isn’t anything to compare. Both releases are identical.')}</h3>
    <div id="changes" class="stack"></div>`;
  for(const id of ['base','head'])bind(id,()=>go(url($('base').value,$('head').value)),'change');
  reviewChanges(comparison,ticket);
}

function bindHistory(r,selected,readme,ticket){
  let cursor=0;
  const versions=r.versions;
  const history=$('file-history');
  const more=$('more-history');
  const mount=$('history-rows');
  async function loadNext(){
    const end=Math.min(cursor+6,versions.length);
    for(;cursor<end;cursor++){
      const v=versions[cursor];
      const data=v.id===r.release?r:await api(project(r.id)+'?release='+encodeURIComponent(v.id));
      if(ticket!==epoch)return;
      const file=readme?(data.body?{id:'readme'}:null):data.files.find(f=>f.name===selected.name);
      const url=repoURL(r.id,'code',{release:v.id,file:file?.id});
      const row=document.createElement('div');
      row.className='between history-row';
      row.innerHTML=`<div>${file?`<a href="${url}"><b>${esc(v.version)}</b></a>`:`${esc(v.version)} · ${t('文件不存在','Absent')}`}
        ${v.id===r.release?`<span class="pill latest">${t('当前查看','Viewing')}</span>`:''}
        <time>${date(v.published)}</time></div>
        ${cursor+1<versions.length?`<a class="button gh-action-btn" href="${repoURL(r.id,'releases',{base:versions[cursor+1].id,release:v.id})}">${icon('diff')} ${t('比较','Compare')}</a>`:''}`;
      mount.appendChild(row);
    }
    more.hidden=cursor===versions.length;
  }
  bind('more-history',loadNext);
  bind('history',()=>{
    history.hidden=!history.hidden;
    $('history').setAttribute('aria-expanded',String(!history.hidden));
    if(!history.hidden&&!cursor)more.click();
  });
}

function fileCode(text,truncated=false,makeLink){
  if(text===null)return `<div class="pad hint">${t('二进制文件无法预览，请下载查看。','Binary file. Download to view it.')}</div>`;
  const lines=text.replace(/\r\n?/g,'\n').replace(/\n$/,'').split('\n'),count=Math.min(5000,lines.length);
  const nums=Array.from({length:count},(_,i)=>`<a data-line="${i+1}" href="${makeLink(i+1)}">${i+1}</a>`).join('\n');
  const body=lines.slice(0,count).map((s,i)=>`<span data-row="${i+1}">${esc(s)}</span>`).join('\n');
  const listing=`<div class="source" dir="ltr"><pre class="numbers">${nums}</pre><pre><code>${body}</code></pre></div>`;
  return listing+(count<lines.length||truncated?`<p class="notice">${t('已显示部分内容。请下载完整文件。','Partial preview. Download for the full file.')}</p>`:'');
}

function bindCodeLines(link,file,q,ticket){
  const source=$('source');
  const lineLink=n=>link({file,line:n});
  const mark=(n,scroll)=>{
    const active=source.querySelector(`[data-line="${n}"]`);
    if(!active)return;
    for(const old of source.querySelectorAll('.marked'))old.classList.remove('marked');
    active.classList.add('marked');
    const row=source.querySelector(`[data-row="${n}"]`);
    row.classList.add('marked');
    if(scroll)requestAnimationFrame(()=>{if(ticket===epoch)active.scrollIntoView({block:'center'})});
  };
  const initial=Number(q.get('line'));
  if(Number.isInteger(initial)&&initial>0)mark(initial,true);
  source.addEventListener('click',e=>{
    const anchor=e.target.closest('a[data-line]');
    if(!anchor||e.metaKey||e.ctrlKey||e.altKey||e.shiftKey)return;
    e.preventDefault();
    const n=anchor.dataset.line;
    mark(n,false);
    activeHash=lineLink(n);
    history.replaceState(history.state,'',activeHash);
  });
}

async function repository(r,section,q,ticket){
  const link=opts=>repoURL(r.id,section,{release:r.release,...opts});
  const target=$('repo-content');
  const releaseURL=repoURL(r.id,'releases',{release:r.release});
  const previous=r.versions[r.versions.findIndex(v=>v.id===r.release)+1];
  const compare=previous||r.versions.find(v=>v.id!==r.release);
  const compareLink=compare?`<a class="button" id="compare-releases" href="${repoURL(r.id,'releases',{release:r.release,base:compare.id})}">${icon('diff')} ${t('比较版本','Compare')}</a>`:'';
  if(section==='releases'){
    if(q.has('base'))return compareReleases(r,q.get('base'),ticket);
    target.innerHTML=`<div class="release-grid">
    <nav class="box versions" aria-label="${labels.releases}"><h3 class="section">${labels.releases} <span class="count">${r.versions.length}</span></h3>
      ${r.versions.map(v=>`<a href="${link({release:v.id})}" ${r.release===v.id?'aria-current="page"':''}>${icon('releases')} ${esc(v.version)} <time>${date(v.published)}</time></a>`).join('')}
    </nav>
    <section class="stack">
      <div class="between wide-mobile">${compareLink||`<span class="hint">${labels.releases}</span>`}${r.mine?`<a class="button primary" href="${page('edit',{id:r.id,new:r.draft?'':'1'})}">${icon('plus')} ${r.draft?labels.edit:labels.release}</a>`:''}</div>
      <div class="box"><div class="section between wide-mobile"><h2>${esc(r.version)} ${r.release===r.current?`<span class="pill latest">${labels.latest}</span>`:''}</h2>
      <a class="button gh-action-btn" href="${repoURL(r.id,'code',{release:r.release})}">${icon('code')} ${t('浏览代码','Browse files')}</a></div>
      <div class="pad"><div class="row hint rel-meta">${avatarChip(r.author)}<b>${esc(r.author)}</b><span>${t('发布于','released this on')}</span><time>${date(r.published)}</time></div><div class="markdown">${markdown(r.notes||r.summary)}</div></div></div>
      <div class="box"><div class="section"><h3>${t('Assets 发行附件','Assets')} <span class="count">${r.files.length}</span></h3></div>
        ${r.files.length?r.files.map(f=>fileRow(f)).join(''):`<p class="pad hint">${t('这个版本仅包含 README。','This release contains only a README.')}</p>`}
      </div>
    </section></div>`;
    return;
  }
  const available=browsableFiles(r);
  const path=q.get('path');
  if(path){
    const match=available.find(f=>f.name===path);
    const opts={};
    if(match){
      opts.file=match.id;
      if(q.has('line'))opts.line=q.get('line');
    }else if(path.endsWith('/')&&r.files.some(f=>f.name.startsWith(path)))opts.dir=path;
    else toast(t('此版本没有该路径，已返回仓库根目录。','Path missing in this release. Showing the repository root.'));
    activeHash=link(opts);
    history.replaceState(history.state,'',activeHash);
    q=new URLSearchParams(opts);
  }
  const file=q.get('file'),readme=file==='readme'&&!!r.body;
  const selected=readme?{name:'README.md'}:r.files.find(f=>f.id===file);
  const dir=selected?selected.name.slice(0,selected.name.lastIndexOf('/')+1):q.get('dir')||'';
  if((file&&!selected)||(dir&&(!dir.endsWith('/')||!r.files.some(f=>f.name.startsWith(dir)))))throw Error('notFound');
  const crumbs=`<nav class="crumb path"><a href="${link({})}">${esc(r.title)}</a>${dir.split('/').filter(Boolean).map((part,index,array)=>` / <a href="${link({dir:array.slice(0,index+1).join('/')+'/'})}">${esc(part)}</a>`).join('')}${selected?' / <b>'+esc(selected.name.split('/').at(-1))+'</b>':''}</nav>`;
  const description=`<div class="box"><div class="section readme-head">${icon('mine')} README.md</div><article class="pad markdown">${markdown(r.body)}</article></div>`;
  const repoShareUrl=new URL(repoURL(r.id,'code',{release:r.release}),location.href).href;
  target.innerHTML=`<div class="repo-grid"><section class="stack">
    <div class="between toolbar">
      <label class="row">${icon('branch')}<select id="version" class="version" aria-label="${labels.version}">${r.versions.map(v=>`<option value="${v.id}" ${r.release===v.id?'selected':''}>${esc(v.version)}${v.id===r.current?' · '+labels.latest:''}</option>`).join('')}</select></label>
      ${available.length?`<button id="find-file" aria-expanded="false" aria-controls="file-search">${icon('find')} ${t('Go to file','Go to file')}</button>`:''}
      <div class="code-menu-wrap">
        <button id="code-menu-btn" class="primary" aria-expanded="false" aria-controls="code-popover">${icon('code')} ${t('Code','Code')} ${icon('caret')}</button>
        <div class="code-popover" id="code-popover" hidden>
          <h4>${icon('share')} ${t('仓库地址','Repository link')}</h4>
          <div class="code-copy-row">
            <input readonly value="${esc(repoShareUrl)}" id="repo-url-input" aria-label="${t('仓库链接','Repository URL')}">
            <button type="button" id="copy-repo-url" title="${t('复制链接','Copy')}">${icon('copy')}</button>
          </div>
          <div class="code-popover-links">
            <a href="${releaseURL}">${icon('download')} ${t('下载发行版附件','Download release assets')} (${r.files.length})</a>
            ${r.mine?`<a href="${page('edit',{id:r.id,new:r.draft?'':'1'})}">${icon('plus')} ${r.draft?labels.edit:labels.release}</a>`:''}
          </div>
        </div>
      </div>
    </div>
    <div class="box pad stack" hidden id="file-search"><input id="filename" type="search" placeholder="${t('输入文件路径…','Type a file path…')}" aria-label="${t('查找文件','Find file')}"><div id="matches" class="stack small"></div></div>
    ${dir||file?crumbs:''}
    ${selected?`<section class="box"><div class="between section wide-mobile"><h3 class="file-head-title">${icon('file')} ${esc(selected.name.split('/').at(-1))}</h3>
      <div class="actions"><button id="copy-source" class="gh-action-btn">${icon('copy')} ${t('复制','Copy')}</button>
      <button id="history" class="gh-action-btn" aria-expanded="false" aria-controls="file-history">${icon('latest')} ${t('历史','History')}</button></div></div>
      <div id="file-history" hidden><div id="history-rows"></div><button id="more-history">${t('更多版本','More releases')}</button></div>
      <div id="source" aria-live="polite"><p class="pad">${t('正在加载…','Loading…')}</p></div>
      ${readme?'':fileRow(selected)}</section>`:
      fileTree(r,dir,link)+(!dir&&r.body?description:'')}
    </section>${repoAside(r)}</div>`;
  const closeCodeMenu=()=>{
    const pop=$('code-popover'),btn=$('code-menu-btn');
    if(!pop||pop.hidden)return;
    pop.hidden=true;
    btn?.setAttribute('aria-expanded','false');
  };
  bind('code-menu-btn',ev=>{
    ev.stopPropagation();
    const pop=$('code-popover');
    pop.hidden=!pop.hidden;
    $('code-menu-btn').setAttribute('aria-expanded',String(!pop.hidden));
  });
  const codeDismiss=new AbortController();
  if(typeof setRouteCleanup==='function')setRouteCleanup(()=>codeDismiss.abort());
  document.addEventListener('click',ev=>{
    const pop=$('code-popover');
    if(!pop||!pop.isConnected||ticket!==epoch){codeDismiss.abort();return}
    if(!pop.hidden&&!ev.target.closest?.('.code-menu-wrap'))closeCodeMenu();
  },{signal:codeDismiss.signal});
  document.addEventListener('keydown',ev=>{
    const pop=$('code-popover');
    if(!pop||!pop.isConnected||ticket!==epoch){codeDismiss.abort();return}
    if(ev.key==='Escape'&&!pop.hidden){ev.preventDefault();closeCodeMenu();$('code-menu-btn')?.focus()}
  },{signal:codeDismiss.signal});
  bind('copy-repo-url',async()=>{
    try{await navigator.clipboard.writeText(repoShareUrl);toast(t('链接已复制','Copied!'))}
    catch{$('repo-url-input').select()}
  });
  bind('version',()=>{
    const path=selected?.name||dir;
    const line=$('source')?.querySelector('[data-line].marked')?.dataset.line;
    go(link({release:$('version').value,...(path?{path}:{}),...(line?{line}:{})}));
  },'change');
  bind('remove',()=>removeProject(r,false));
  function search(){
    const searchTerm=$('filename').value.trim().toLowerCase();
    const entries=available.filter(f=>f.name.toLowerCase().includes(searchTerm));
    $('matches').innerHTML=entries.map(f=>`<a href="${link({file:f.id})}">${icon('file')} ${esc(f.name)}</a>`).join('')||t('未找到文件','No files found');
  }
  bind('find-file',()=>{
    const box=$('file-search');
    box.hidden=!box.hidden;
    $('find-file').setAttribute('aria-expanded',String(!box.hidden));
    if(!box.hidden){search();$('filename').focus()}
  });
  $('filename')?.addEventListener('keydown',ev=>{
    if(ev.key==='Escape'){
      ev.preventDefault();
      $('find-file').click();
      $('find-file').focus();
    }else if(ev.key==='Enter'&&!ev.isComposing)$('matches').querySelector('a')?.click();
  });
  $('filename')?.addEventListener('input',search);
  if(!selected)return;
  bindHistory(r,selected,readme,ticket);
  $('copy-source').hidden=true;
  async function loadPreview(){
    const source=$('source');
    source.setAttribute('aria-busy','true');
    try{
      const preview=readme?{text:r.body}:await api('./api/files/'+selected.id+'/preview');
      if(ticket!==epoch)return;
      source.innerHTML=fileCode(preview.text,preview.truncated,n=>link({file,line:n}));
      bindCodeLines(link,file,q,ticket);
      if(preview.text!==null&&!preview.truncated){
        $('copy-source').hidden=false;
        bind('copy-source',async()=>{
          try{
            await navigator.clipboard.writeText(preview.text);
            toast(t('内容已复制','Contents copied'));
          }catch{
            const range=document.createRange();
            range.selectNodeContents(source.querySelector('code'));
            const selection=window.getSelection();
            selection.removeAllRanges();
            selection.addRange(range);
            toast(t('浏览器未允许复制，已选中预览内容。','Clipboard unavailable. Preview text selected.'));
          }
        });
      }
    }catch(e){
      if(ticket!==epoch)return;
      source.innerHTML=`<div class="pad stack"><p role="alert">${t('预览加载失败。','Preview unavailable.')} ${esc(message(e))}</p>
        <button id="retry-preview">${t('重新加载预览','Retry preview')}</button></div>`;
      bind('retry-preview',loadPreview);
    }finally{source.setAttribute('aria-busy','false')}
  }
  await loadPreview();
}
