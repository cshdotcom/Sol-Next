'use strict';

// Keep comparisons bounded on phones. Trim equal ends, then use LCS for small edits.
function compareLines(before,after){
  const rawBefore=before,rawAfter=after;
  before=before.replace(/\r\n?/g,'\n');
  after=after.replace(/\r\n?/g,'\n');
  if(before===after){
    const label=rawBefore===rawAfter?t('预览范围内的文本相同。','The previewed text is identical.'):
      t('仅换行格式不同，文本内容相同。','Only line endings changed. The text is identical.');
    return `<p class="pad hint">${label}</p>`;
  }
  const a=before?before.split('\n'):[],b=after?after.split('\n'):[];
  let head=0,endA=a.length,endB=b.length;
  while(head<Math.min(endA,endB)&&a[head]===b[head])head++;
  while(endA>head&&endB>head&&a[endA-1]===b[endB-1]){endA--;endB--}
  const n=endA-head,m=endB-head;
  const small=n&&m&&n*m<=350000;
  const cells=small?new Uint16Array((n+1)*(m+1)):null;
  const at=(i,j)=>i*(m+1)+j;
  if(small)for(let i=n-1;i>=0;i--)for(let j=m-1;j>=0;j--){
    cells[at(i,j)]=a[i+head]===b[j+head]?1+cells[at(i+1,j+1)]:Math.max(cells[at(i+1,j)],cells[at(i,j+1)]);
  }
  const start=Math.max(0,head-3),lines=[];
  const add=(sign,i,j,body)=>lines.push(`<div class="${sign==='+'?'plus':sign==='-'?'minus':'context'}"><span>${i||''}</span><span>${j||''}</span><code>${sign} ${esc(body)}</code></div>`);
  for(let i=start;i<head;i++)add(' ',i+1,i+1,a[i]);
  let i=head,j=head;
  while((i<endA||j<endB)&&lines.length<2000){
    if(i<endA&&j<endB&&a[i]===b[j]){add(' ',i+1,j+1,a[i]);i++;j++}
    else if(j>=endB||(i<endA&&(!small||cells[at(i-head+1,j-head)]>=cells[at(i-head,j-head+1)]))){add('-',i+1,null,a[i]);i++}
    else {add('+',null,j+1,b[j]);j++}
  }
  const more=i<endA||j<endB;
  if(!more)for(let x=0;x<Math.min(3,a.length-endA);x++)add(' ',i+x+1,j+x+1,a[i+x]);
  return `<div class="diff" dir="ltr">${lines.join('')}</div>${more?`<p class="notice">${t('仅展示前 2000 行差异。','Only the first 2,000 lines are shown.')}</p>`:''}`;
}

function reviewChanges(pr,ticket){
  const changes=[...pr.changes];
  if(pr.oldBody!==pr.newBody)changes.unshift({name:'README.md',readme:true,status:'modified'});
  const names={added:t('新增','Added'),removed:t('删除','Deleted'),modified:t('修改','Modified')};
  $('changes').innerHTML=changes.map((f,i)=>`<details class="change box" id="change-${i}">
    <summary class="section">${icon('diff')} <span>${esc(f.name)}</span> <span class="pill">${names[f.status]}</span></summary>
    <div class="comparison"></div></details>`).join('');
  changes.forEach((f,i)=>{
    const box=$('change-'+i),target=box.querySelector('.comparison');
    let loaded=false;
    async function loadChange(){
      if(!box.open||loaded||ticket!==epoch)return;
      loaded=true;
      target.textContent=t('正在对比…','Comparing…');
      const preview=id=>id?api('./api/files/'+id+'/preview'):{text:''};
      try{
        const [a,b]=f.readme?[{text:pr.oldBody},{text:pr.newBody}]:await Promise.all([preview(f.before),preview(f.after)]);
        if(ticket!==epoch)return;
        const unavailable=a.text===null||b.text===null;
        const text=unavailable?`<p class="notice">${t('二进制文件，请下载后比较。','Binary file. Download to compare.')}</p>`:compareLines(a.text,b.text);
        const more=a.truncated||b.truncated?`<p class="notice">${t('此差异基于文件开头的预览，请下载原件后核实完整变更。','Only the file prefixes were compared. Download both files to review all changes.')}</p>`:'';
        const link=(id,label)=>id?`<a href="./api/files/${id}" download>${icon('download')} ${label}</a>`:'';
        target.innerHTML=text+more+(f.readme?'':`<div class="section actions">${link(f.before,t('变更前','Before'))} ${link(f.after,t('变更后','After'))}</div>`);
      }catch(e){
        if(ticket!==epoch)return;
        loaded=false;
        target.innerHTML=`<div class="pad stack"><p role="alert">${esc(message(e))}</p>
          <button id="retry-change-${i}">${t('重新比较','Retry comparison')}</button></div>`;
        bind('retry-change-'+i,loadChange);
      }
    }
    box.addEventListener('toggle',loadChange);
    if(i===0)box.open=true;
  });
}

async function collaboration(r,tab,q,ticket){
  const pulls=tab==='pulls',target=$('repo-content'),endpoint=project(r.id)+'/'+tab;
  const link=(opts={})=>repoURL(r.id,tab,opts);
  const create=pulls?t('新建合并请求','New pull request'):t('新建议题','New issue');
  const next=state.user?link({new:1}):page('login',{next:link({new:1})});
  const states=pulls?['open','merged','closed']:['open','closed'];
  const offset=Math.max(0,Number.parseInt(q.get('offset'),10)||0);
  const selected=states.includes(q.get('state'))?q.get('state'):'open';
  const listQuery={state:selected,...(offset?{offset}:{})};
  const backLink=`<div class="crumb crumb-tight"><a href="${link(listQuery)}">${icon('back')} ${labels[tab]}</a></div>`;
  const number=q.get('number');
  const badge=entry=>`<span class="badge ${esc(entry.state)}">${icon(entry.state==='open'?(pulls?'pull':'issue'):'check')} ${labels[entry.state]}</span>`;
  const byline=entry=>`${avatarChip(entry.author)}<a href="${page('latest',{author:entry.author})}">${esc(entry.author)}</a><span>${t('发布于','commented on')}</span><time>${date(entry.created)}</time>`;
  if(q.has('new')){
    if(!state.user)return go(loginLink());
    if(pulls&&!r.myFork){
      target.innerHTML=backLink+`<section class="box pad stack"><h2>${create}</h2><p>${t('先从上游仓库创建派生仓库，发布修改后的版本，再向上游发起合并请求。','Fork the upstream repository, publish your changes there, then open a pull request upstream.')}</p>
      ${r.parent?`<a class="button primary" href="${repoURL(r.parent.id,'pulls',{new:1})}">${t('向上游提交','Submit upstream')}</a>`:
        r.mine||r.license==='reserved'?`<p class="notice">${r.mine?t('仓库所有者可以直接发布新版本。','As the owner, you can publish a new release.'):t('此仓库保留所有权利，不支持派生。','This repository reserves all rights and cannot be forked.')}</p>`:
        `<button id="create-fork" class="primary">${icon('fork')} Fork</button>`}</section>`;
      bind('create-fork',()=>$('fork').click());
      return;
    }
    target.innerHTML=backLink+`<form class="box pad stack" id="create-topic"><h2>${create}</h2>
    ${pulls?`<div class="notice">${t('从你的派生仓库提交 README 和文件变更。合并时保留上游项目资料。','Submit README and file changes from your fork. The upstream project metadata is preserved.')}
      <p class="fork-hint"><a href="${repoURL(r.myFork)}">${t('我的派生仓库','My fork')}</a> → ${esc(r.author)}/${esc(r.title)}</p></div>`:''}
    <label>${t('标题','Title')}<input name="title" required maxlength="160" placeholder="${t('标题','Title')}"></label>
    <label>${t('描述','Description')}<textarea name="body" rows="8" maxlength="10000" placeholder="${t('写下详细描述，支持 Markdown…','Leave a comment…')}"></textarea></label>
    <p class="hint">${t('内容将公开显示，支持 GitHub Flavored Markdown。','Public post. GitHub Flavored Markdown supported.')}</p>
    <div class="error" role="alert"></div><div class="actions actions-end"><button class="primary">${create}</button></div></form>`;
    $('create-topic').oninput=()=>{dirty=true};
    bind('create-topic',async()=>{
      const input=Object.fromEntries(new FormData($('create-topic')));
      if(pulls)input.source=r.myFork;
      const entry=await api(endpoint,input);
      if(ticket===epoch){dirty=false;go(link({number:entry.number}))}
    },'submit');
    return;
  }
  if(!number){
    const {items,more}=await api(endpoint+'?'+new URLSearchParams({state:selected,offset}));
    if(ticket!==epoch)return;
    const upstream=pulls&&r.parent?`<a class="button" href="${repoURL(r.parent.id,'pulls',{new:1})}">${icon('pull')} ${t('向上游提交','Contribute')}</a>`:'';
    target.innerHTML=`<div class="between wide-mobile">
      <div class="hint">${pulls?t('审查派生仓库提交的变更并合并发布。','Review and merge changes from forks.'):t('跟踪问题、功能建议与改进讨论。','Track bugs, feature requests, and ideas.')}</div>
      <div class="actions">${upstream}<a class="button primary" href="${next}">${create}</a></div></div>
      <div class="box topics">
        <div class="gh-list-header">
          <div class="gh-state-tabs">${states.map(value=>`<a class="${selected===value?'selected':''}" href="${link({state:value})}">${icon(value==='open'?(pulls?'pull':'issue'):'check')} ${labels[value]}</a>`).join('')}</div>
        </div>
        ${items.map(entry=>`<div class="topic row">
          <span class="${esc(entry.state)} state-icon">${icon(pulls?'pull':'issue')}</span>
          <div><a href="${link({number:entry.number,...listQuery})}"><b>${esc(entry.title)}</b></a>
          <div class="hint">#${entry.number} ${t('由','opened by')} <a href="${page('latest',{author:entry.author})}">${esc(entry.author)}</a> · <time>${date(entry.created)}</time></div></div>
          ${entry.comments?`<span class="hint row comment-count">${icon('chat')} ${entry.comments}</span>`:''}
        </div>`).join('')||`<div class="empty">${icon(pulls?'pull':'issue')}<h3>${t('这里还没有内容','No results matched your search.')}</h3><p>${pulls?t('派生仓库可向上游提交文件和 README 变更。','Use a fork to propose changes to files and the README.'):t('提交建议、报告问题或讨论改进方案。','Share an idea, report a bug, or start a discussion.')}</p></div>`}
      </div>
      <div class="actions center">${offset?`<a class="button" href="${link({state:selected,offset:Math.max(0,offset-20)})}">${t('上一页','Previous')}</a>`:''}${more?`<a class="button" href="${link({state:selected,offset:offset+20})}">${t('下一页','Next')}</a>`:''}</div>`;
    return;
  }
  if(!/^[1-9]\d*$/.test(number))throw Error('notFound');
  const itemRoute=endpoint+'/'+number;
  const entry=await api(itemRoute);
  if(ticket!==epoch)return;
  const opened=entry.state==='open',canManage=state.user&&(entry.mine||r.mine)&&entry.state!=='merged';
  const comment=item=>`<article class="comment"><div class="section">${byline(item)}</div>
    <div class="pad markdown">${markdown(item.body||'')||`<em class="hint">${t('未填写描述','No description provided.')}</em>`}</div></article>`;
  const merge=pulls&&opened&&(entry.mergeable?(
    r.mine?`<form id="merge" class="box pad stack merge-box">
    <h3>${icon('check')} ${t('可以合并','This branch has no conflicts with the base branch')}</h3>
    <p class="hint">${t('将派生仓库的文件和 README 合并为新的公开发行版。','Merge the fork’s files and README into a new public release.')}</p>
    <label>${labels.version}<input name="version" required maxlength="40" placeholder="v1.0.1"></label><div class="error" role="alert"></div>
    <div class="actions"><button class="primary">${t('合并并发布','Merge pull request')}</button></div></form>`:
    `<p class="notice">${t('等待上游仓库所有者合并。','Waiting for the upstream owner to merge.')}</p>`):
    `<p class="notice">${t('当前无法合并。请检查版本、许可协议和未发布的草稿。','Cannot merge. Check the release versions, licenses, and any pending draft.')}</p>`);
  target.innerHTML=backLink+`<div class="gh-issue-head stack small">
    <h1>${esc(entry.title)} <span class="hint">#${entry.number}</span></h1>
    <div class="actions">${badge(entry)}
      <span class="hint"><b>${esc(entry.author)}</b> ${t('创建于','opened this on')} ${date(entry.created)} · ${entry.comments} ${t('条回复','comments')}</span>
      ${pulls&&entry.source?`<span class="pill">${esc(entry.source.author)}/${esc(entry.source.title)} → ${esc(r.author)}/${esc(r.title)}</span>`:''}
    </div>
    ${entry.merged?`<div><a class="button gh-action-btn" href="${repoURL(r.id,'releases',{release:entry.merged})}">${icon('releases')} ${t('查看合并发行版','View merged release')}</a></div>`:''}
  </div>
  <div class="gh-timeline">
    ${comment(entry)}
    ${pulls?`<div><h3 class="changes-title">${t('变更文件','Files changed')} <span class="count">${entry.changes.length+Number(entry.oldBody!==entry.newBody)}</span></h3><div id="changes" class="stack small"></div></div>${merge||''}`:''}
    <div id="replies" class="stack">${entry.replies.map(comment).join('')}</div>
  </div>
  <button id="more-replies" ${entry.replies.length>=entry.comments?'hidden':''}>${t('加载更多回复','Load more comments')}</button>
  ${state.user?`<form id="reply" class="box pad stack">
    <label>${t('添加评论','Add a comment')}<textarea name="body" required rows="4" maxlength="3000" placeholder="${t('输入评论，支持 Markdown…','Leave a comment…')}"></textarea></label>
    <div class="error" role="alert"></div><div class="actions actions-end">
    ${canManage?`<button type="button" id="toggle-state">${opened?t('关闭','Close'):t('重新开启','Reopen')}</button>`:''}
    <button class="primary">${t('发表评论','Comment')}</button>
    </div></form>`:`<div class="notice"><a href="${loginLink()}" class="button primary">${t('登录后参与讨论','Sign in to comment')}</a></div>`}`;
  if(pulls)reviewChanges(entry,ticket);
  bind('more-replies',async()=>{
    const batch=await api(itemRoute+'?offset='+entry.replies.length);
    if(ticket!==epoch)return;
    entry.replies.push(...batch.replies);
    $('replies').insertAdjacentHTML('beforeend',batch.replies.map(comment).join(''));
    $('more-replies').hidden=!batch.replies.length||entry.replies.length>=entry.comments;
  });
  const reply=$('reply')?.elements.body;
  const version=$('merge')?.elements.version;
  const track=()=>{dirty=Boolean(reply?.value||version?.value)};
  reply?.addEventListener('input',track);
  version?.addEventListener('input',track);
  let updating=false;
  const update=async(action,data)=>{
    if(updating)return;
    updating=true;
    const user=state.user?.id;
    const controls=target.querySelectorAll('#reply button,#merge button');
    controls.forEach(button=>button.disabled=true);
    try{
      await api(itemRoute+'/'+action,data);
      if(ticket!==epoch)return;
      const pending=action==='comments'&&reply.value===data.body?'':reply.value;
      const tag=action==='merge'?'':version?.value;
      dirty=false;
      await route(false);
      if(epoch!==ticket+1||state.user?.id!==user)return;
      const box=$('reply')?.elements.body;
      if(box&&pending){
        box.value=pending;
        dirty=true;
      }
      if(tag&&$('merge')){
        $('merge').elements.version.value=tag;
        dirty=true;
      }
      if(box)box.scrollIntoView({block:'nearest'});
    }finally{
      updating=false;
      controls.forEach(button=>button.disabled=false);
    }
  };
  bind('reply',()=>update('comments',Object.fromEntries(new FormData($('reply')))),'submit');
  bind('toggle-state',()=>update('state',{state:opened?'closed':'open'}));
  bind('merge',async()=>{
    const version=$('merge').elements.version.value.trim();
    if(!version)throw Error('invalid');
    if(!confirm(t('确定公开发布此合并版本？','Publish this merge as a public release?')))return;
    await update('merge',{base:entry.base,head:entry.head,version});
  },'submit');
}
