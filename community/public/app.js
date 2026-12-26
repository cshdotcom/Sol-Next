'use strict';
try{const savedMode=localStorage.getItem('cg-color-mode');if(savedMode==='light'||savedMode==='dark')document.documentElement.dataset.colorMode=savedMode}catch{}
const $=id=>document.getElementById(id);
let routeCleanup=null;
function setRouteCleanup(fn){
  if(routeCleanup){try{routeCleanup()}catch{}}
  routeCleanup=fn;
}
const rawLang=(new URL(location.href).searchParams.get('lang') || navigator.language || 'en-US').trim().replace(/_/g,'-');
const cleanLang=(()=>{
  if(!/^[A-Za-z]{2,3}(?:-[A-Za-z0-9]{2,8}){0,3}$/.test(rawLang))return 'en-US';
  try{
    const canonical=typeof Intl?.getCanonicalLocales==='function'?Intl.getCanonicalLocales(rawLang):[rawLang];
    const tag=canonical[0];
    if(!tag)return 'en-US';
    if(typeof Intl?.DateTimeFormat==='function')new Intl.DateTimeFormat(tag);
    return tag;
  }catch{return 'en-US'}
})();
const langLower=cleanLang.toLowerCase();
const zhHans=/^zh(?:-hans(?:[-_]|$)|-cn(?:[-_]|$)|-sg(?:[-_]|$)|$)/.test(langLower);
const zhHant=!zhHans && /^zh(?:-hant|-tw|-hk|-mo)(?:[-_]|$)/.test(langLower);
const zh=zhHans||zhHant;
document.documentElement.lang=cleanLang;
document.documentElement.dir=/^(?:ar|fa|ur|he|iw)(?:[-_]|$)/.test(langLower)?'rtl':'ltr';
const s2tPairs=[
  ['项目','專案'],['仓库','儲存庫'],['议题','議題'],['合并请求','合併請求'],['发行版','發行版'],
  ['代码','程式碼'],['星标','星標'],['讨论','討論'],['草稿','草稿'],['技能','技能'],['工作流','工作流程'],
  ['设计','設計'],['登录','登入'],['注册','註冊'],['社区','社群'],['账号','帳號'],['密码','密碼'],
  ['用户名','使用者名稱'],['版本号','版本號'],['许可协议','授權條款'],['版本说明','版本說明'],
  ['附件','附件'],['删除','刪除'],['举报','檢舉'],['保留所有权利','保留所有權利'],['新建','新建'],
  ['编辑','編輯'],['发布','發佈'],['搜索','搜尋'],['查找','尋找'],['筛选','篩選'],['清除','清除'],
  ['创建','建立'],['上传','上傳'],['下载','下載'],['复制','複製'],['链接','連結'],['公开','公開'],
  ['私密','私密'],['仅自己可见','僅自己可見'],['切换','切換'],['浅色','淺色'],['深色','深色'],
  ['主题','主題'],['语言','語言'],['评论','留言'],['话题','話題'],['标签','標籤'],['类别','類別'],
  ['编写','編寫'],['预览','預覽'],['暂存','暫存'],['放弃','放棄'],['更改','變更'],['恢复','恢復'],
  ['退出','登出'],['确认','確認'],['继续','繼續'],['返回','返回'],['加载','載入'],['重试','重試'],
  ['联网','連線'],['网络','網路'],['断开','中斷'],['超时','逾時'],['异常','異常'],['请先','請先'],
  ['请','請'],['检查','檢查'],['填写','填寫'],['选择','選擇'],['文件','檔案'],['目录','目錄'],
  ['存储','儲存'],['空间','空間'],['额度','額度'],['频繁','頻繁'],['无效','無效'],['失效','失效'],
  ['关联','關聯'],['重复','重複'],['移除','移除'],['旧','舊'],['两边','兩邊'],['同一','同一'],
  ['待处理','待處理'],['没有','沒有'],['暂无','暫無'],['全部','全部'],['显示','顯示'],['隐藏','隱藏'],
  ['更新于','更新於'],['评论于','留言於'],['上一页','上一頁'],['下一页','下一頁'],['跳至正文','跳至內文'],
  ['全球','全球'],['开源','開源'],['开发者','開發者'],['协作','協作'],['聊天室','聊天室'],['实时','即時'],
  ['参与','參與'],['说明','說明'],['文档','文件'],['作品','作品'],['独立','獨立'],['相互','相互'],
  ['字符','字元'],['首位','首字'],['字母','字母'],['数字','數字'],['下划线','底線'],['连字符','連字號'],
  ['位数','位'],['至少','至少'],['需要','需要'],['正在','正在'],['已','已'],['未','未'],['还','還'],
  ['这','這'],['个','個'],['与','與'],['为','為'],['从','從'],['将','將'],['并','並'],['及','及'],
  ['后','後'],['里','裡'],['点','點'],['页','頁'],['关','關'],['开','開'],['启','啟'],['闭','閉'],
  ['仅','僅'],['凭','憑'],['据','據'],['密','密'],['钥','鑰'],['个','個'],['信','訊'],['息','息'],
  ['权','權'],['限','限'],['简','簡'],['介','介'],['备','備'],['好','好'],['导','導'],['入','入'],
  ['处','處'],['理','理'],['错','錯'],['误','誤'],['长','長'],['度','度'],['占','佔'],['换','換'],
  ['空','空'],['超','超'],['过','過'],['制','制'],['额','額'],['操','操'],['作','作'],['变','變'],
  ['无','無'],['执','執'],['行','行'],['路','路'],['径','徑'],['协','協'],['议','議'],['发','發'],
  ['现','現'],['藏','藏'],['设','設'],['备','備'],['标','標'],['签','籤'],['话','話'],['题','題'],
  ['详','詳'],['细','細'],['结','結'],['构','構'],['保','保'],['留','留'],['丢','丟'],['失','失'],
  ['离','離'],['吗','嗎'],['？','？'],['！','！'],['（','（'],['）','）'],
];
function toTraditional(text){
  let out=text;
  for(const [s,tChar] of s2tPairs) if(out.includes(s)) out=out.replaceAll(s,tChar);
  return out;
}
const t=(cn,en)=>zhHans?cn:(zhHant?toTraditional(cn):en);
const esc=v=>String(v??'').replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));

/* Crisp 16x16 GitHub Octicon SVG paths */
const icons={
  plus:'M7.75 2a.75.75 0 0 1 .75.75V7h4.25a.75.75 0 0 1 0 1.5H8.5v4.25a.75.75 0 0 1-1.5 0V8.5H2.75a.75.75 0 0 1 0-1.5H7V2.75A.75.75 0 0 1 7.75 2Z',
  find:'M10.68 11.74a6 6 0 0 1-7.922-8.982 6 6 0 0 1 8.982 7.922l3.04 3.04a.749.749 0 0 1-.326 1.275.749.749 0 0 1-.734-.215ZM11.5 7a4.499 4.499 0 1 0-8.997 0A4.499 4.499 0 0 0 11.5 7Z',
  discover:'M8 0a8 8 0 1 1 0 16A8 8 0 0 1 8 0ZM1.5 8a6.5 6.5 0 1 0 13 0 6.5 6.5 0 0 0-13 0Zm9.78-2.22-2.22 4.44-4.44 2.22 2.22-4.44 4.44-2.22Z',
  latest:'M8 0a8 8 0 1 1 0 16A8 8 0 0 1 8 0ZM1.5 8a6.5 6.5 0 1 0 13 0 6.5 6.5 0 0 0-13 0Zm7-3.25v2.992l2.028.812a.75.75 0 0 1-.557 1.392l-2.5-1A.751.751 0 0 1 7 8.25v-3.5a.75.75 0 0 1 1.5 0Z',
  saved:'M3 2.75C3 1.784 3.784 1 4.75 1h6.5c.966 0 1.75.784 1.75 1.75v11.5a.75.75 0 0 1-1.227.579L8 11.722l-3.773 3.107A.751.751 0 0 1 3 14.25Zm1.75-.25a.25.25 0 0 0-.25.25v9.91l3.023-2.489a.75.75 0 0 1 .954 0l3.023 2.49V2.75a.25.25 0 0 0-.25-.25Z',
  mine:'M2 2.5A2.5 2.5 0 0 1 4.5 0h8.75a.75.75 0 0 1 .75.75v12.5a.75.75 0 0 1-.75.75h-2.5a.75.75 0 0 1 0-1.5h1.75v-2h-8a1 1 0 0 0-.714 1.7.75.75 0 1 1-1.072 1.05A2.495 2.495 0 0 1 2 11.5Zm10.5-1h-8a1 1 0 0 0-1 1v6.708A2.486 2.486 0 0 1 4.5 9h8ZM5 12.25a.25.25 0 0 1 .25-.25h3.5a.25.25 0 0 1 .25.25v3.25a.25.25 0 0 1-.4.2l-1.45-1.087a.249.249 0 0 0-.3 0L5.4 15.7a.25.25 0 0 1-.4-.2Z',
  drafts:'M2 1.75C2 .784 2.784 0 3.75 0h6.586c.464 0 .909.184 1.237.513l2.914 2.914c.329.328.513.773.513 1.237v9.586A1.75 1.75 0 0 1 13.25 16h-9.5A1.75 1.75 0 0 1 2 14.25Zm1.75-.25a.25.25 0 0 0-.25.25v12.5c0 .138.112.25.25.25h9.5a.25.25 0 0 0 .25-.25V6h-2.75A1.75 1.75 0 0 1 9 4.25V1.5Zm6.75.062V4.25c0 .138.112.25.25.25h2.688l-.011-.013-2.914-2.914-.013-.011Z',
  like:'M8 .25a.75.75 0 0 1 .673.418l1.882 3.815 4.21.612a.75.75 0 0 1 .416 1.279l-3.046 2.97.719 4.192a.751.751 0 0 1-1.088.791L8 12.347l-3.766 1.98a.75.75 0 0 1-1.088-.79l.72-4.194L.818 6.374a.75.75 0 0 1 .416-1.28l4.21-.611L7.327.668A.75.75 0 0 1 8 .25Zm0 2.445L6.615 5.5a.75.75 0 0 1-.564.41l-3.097.45 2.24 2.184a.75.75 0 0 1 .216.664l-.528 3.084 2.769-1.456a.75.75 0 0 1 .698 0l2.77 1.456-.53-3.084a.75.75 0 0 1 .216-.664l2.24-2.183-3.096-.45a.75.75 0 0 1-.564-.41L8 2.694Z',
  likeFilled:'M8 .25a.75.75 0 0 1 .673.418l1.882 3.815 4.21.612a.75.75 0 0 1 .416 1.279l-3.046 2.97.719 4.192a.751.751 0 0 1-1.088.791L8 12.347l-3.766 1.98a.75.75 0 0 1-1.088-.79l.72-4.194L.818 6.374a.75.75 0 0 1 .416-1.28l4.21-.611L7.327.668A.75.75 0 0 1 8 .25Z',
  code:'m11.28 3.22 4.25 4.25a.75.75 0 0 1 0 1.06l-4.25 4.25a.749.749 0 0 1-1.275-.326.749.749 0 0 1 .215-.734L13.94 8l-3.72-3.72a.749.749 0 0 1 .326-1.275.749.749 0 0 1 .734.215Zm-6.56 0a.751.751 0 0 1 1.042.018.751.751 0 0 1 .018 1.042L2.06 8l3.72 3.72a.749.749 0 0 1-.326 1.275.749.749 0 0 1-.734-.215L.47 8.53a.75.75 0 0 1 0-1.06Z',
  issue:'M8 9.5a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3ZM8 0a8 8 0 1 1 0 16A8 8 0 0 1 8 0ZM1.5 8a6.5 6.5 0 1 0 13 0 6.5 6.5 0 0 0-13 0Z',
  pull:'M1.5 3.25a2.25 2.25 0 1 1 3 2.122v5.256a2.251 2.251 0 1 1-1.5 0V5.372A2.25 2.25 0 0 1 1.5 3.25Zm5.677-.177L9.573.677A.25.25 0 0 1 10 .854V2.5h1A2.5 2.5 0 0 1 13.5 5v5.628a2.251 2.251 0 1 1-1.5 0V5a1 1 0 0 0-1-1h-1v1.646a.25.25 0 0 1-.427.177L7.177 3.427a.25.25 0 0 1 0-.354ZM3.75 2.5a.75.75 0 1 0 0 1.5.75.75 0 0 0 0-1.5Zm0 9.5a.75.75 0 1 0 0 1.5.75.75 0 0 0 0-1.5Zm8.25.75a.75.75 0 1 0 1.5 0 .75.75 0 0 0-1.5 0Z',
  fork:'M5 5.372v.878c0 .414.336.75.75.75h4.5a.75.75 0 0 0 .75-.75v-.878a2.25 2.25 0 1 1 1.5 0v.878a2.25 2.25 0 0 1-2.25 2.25h-1.5v2.128a2.251 2.251 0 1 1-1.5 0V8.5h-1.5A2.25 2.25 0 0 1 3.5 6.25v-.878a2.25 2.25 0 1 1 1.5 0ZM5 3.25a.75.75 0 1 0-1.5 0 .75.75 0 0 0 1.5 0Zm6.75.75a.75.75 0 1 0 0-1.5.75.75 0 0 0 0 1.5Zm-3 8.75a.75.75 0 1 0-1.5 0 .75.75 0 0 0 1.5 0Z',
  branch:'M9.5 3.25a2.25 2.25 0 1 1 3 2.122V6A2.5 2.5 0 0 1 10 8.5H6a1 1 0 0 0-1 1v1.128a2.251 2.251 0 1 1-1.5 0V5.372a2.25 2.25 0 1 1 1.5 0v1.836A2.493 2.493 0 0 1 6 7h4a1 1 0 0 0 1-1v-.628A2.25 2.25 0 0 1 9.5 3.25Zm-6 0a.75.75 0 1 0 1.5 0 .75.75 0 0 0-1.5 0Zm8.25-.75a.75.75 0 1 0 0 1.5.75.75 0 0 0 0-1.5ZM4.25 12a.75.75 0 1 0 0 1.5.75.75 0 0 0 0-1.5Z',
  bell:'M8 16a2 2 0 0 0 1.985-1.75c.017-.137-.097-.25-.235-.25h-3.5c-.138 0-.252.113-.235.25A2 2 0 0 0 8 16ZM3 5a5 5 0 0 1 10 0v2.947c0 .05.015.098.042.139l1.703 2.555A1.519 1.519 0 0 1 13.482 13H2.518a1.516 1.516 0 0 1-1.263-2.36l1.703-2.554A.255.255 0 0 0 3 7.947Z',
  releases:'M1 7.775V2.75C1 1.784 1.784 1 2.75 1h5.025c.464 0 .91.184 1.238.513l6.25 6.25a1.75 1.75 0 0 1 0 2.474l-5.026 5.026a1.75 1.75 0 0 1-2.474 0l-6.25-6.25A1.752 1.752 0 0 1 1 7.775Zm1.5 0c0 .066.026.13.073.177l6.25 6.25a.25.25 0 0 0 .354 0l5.025-5.025a.25.25 0 0 0 0-.354l-6.25-6.25a.25.25 0 0 0-.177-.073H2.75a.25.25 0 0 0-.25.25ZM6 5a1 1 0 1 1 0 2 1 1 0 0 1 0-2Z',
  file:'M2 1.75C2 .784 2.784 0 3.75 0h6.586c.464 0 .909.184 1.237.513l2.914 2.914c.329.328.513.773.513 1.237v9.586A1.75 1.75 0 0 1 13.25 16h-9.5A1.75 1.75 0 0 1 2 14.25Zm1.75-.25a.25.25 0 0 0-.25.25v12.5c0 .138.112.25.25.25h9.5a.25.25 0 0 0 .25-.25V6h-2.75A1.75 1.75 0 0 1 9 4.25V1.5Zm6.75.062V4.25c0 .138.112.25.25.25h2.688l-.011-.013-2.914-2.914-.013-.011Z',
  folder:'M1.75 1A1.75 1.75 0 0 0 0 2.75v10.5C0 14.216.784 15 1.75 15h12.5A1.75 1.75 0 0 0 16 13.25v-8.5A1.75 1.75 0 0 0 14.25 3H7.5a.25.25 0 0 1-.2-.1l-.9-1.2C6.07 1.26 5.55 1 5 1H1.75Z',
  check:'M13.78 4.22a.75.75 0 0 1 0 1.06l-7.25 7.25a.75.75 0 0 1-1.06 0L2.22 9.28a.751.751 0 0 1 .018-1.042.751.751 0 0 1 1.042-.018L6 10.94l6.72-6.72a.75.75 0 0 1 1.06 0Z',
  copy:'M0 6.75C0 5.784.784 5 1.75 5h1.5a.75.75 0 0 1 0 1.5h-1.5a.25.25 0 0 0-.25.25v7.5c0 .138.112.25.25.25h7.5a.25.25 0 0 0 .25-.25v-1.5a.75.75 0 0 1 1.5 0v1.5A1.75 1.75 0 0 1 9.25 16h-7.5A1.75 1.75 0 0 1 0 14.25ZM5 1.75C5 .784 5.784 0 6.75 0h7.5C15.216 0 16 .784 16 1.75v7.5A1.75 1.75 0 0 1 14.25 11h-7.5A1.75 1.75 0 0 1 5 9.25Zm1.75-.25a.25.25 0 0 0-.25.25v7.5c0 .138.112.25.25.25h7.5a.25.25 0 0 0 .25-.25v-7.5a.25.25 0 0 0-.25-.25Z',
  globe:'M8 0a8 8 0 1 1 0 16A8 8 0 0 1 8 0ZM5.78 8.75a9.64 9.64 0 0 0 1.363 4.177c.255.426.542.832.857 1.215.245-.296.551-.705.857-1.215A9.64 9.64 0 0 0 10.22 8.75Zm4.44-1.5a9.64 9.64 0 0 0-1.363-4.177c-.307-.51-.612-.919-.857-1.215a9.927 9.927 0 0 0-.857 1.215A9.64 9.64 0 0 0 5.78 7.25Zm-5.944 1.5H1.543a6.507 6.507 0 0 0 4.666 5.5c-.123-.181-.24-.365-.352-.552-.715-1.192-1.437-2.874-1.581-4.948Zm-2.733-1.5h2.733c.144-2.074.866-3.756 1.58-4.948.12-.197.237-.381.353-.552a6.507 6.507 0 0 0-4.666 5.5Zm10.181 1.5c-.144 2.074-.866 3.756-1.58 4.948-.12.197-.237.381-.353.552a6.507 6.507 0 0 0 4.666-5.5Zm2.733-1.5a6.507 6.507 0 0 0-4.666-5.5c.123.181.24.365.353.552.714 1.192 1.436 2.874 1.58 4.948Z',
  diff:'M8.75 1.75V5H12a.75.75 0 0 1 0 1.5H8.75v3.25a.75.75 0 0 1-1.5 0V6.5H4A.75.75 0 0 1 4 5h3.25V1.75a.75.75 0 0 1 1.5 0ZM4 13h8a.75.75 0 0 1 0 1.5H4A.75.75 0 0 1 4 13Z',
  chat:'M1.75 1h8.5c.966 0 1.75.784 1.75 1.75v5.5A1.75 1.75 0 0 1 10.25 10H7.061l-2.574 2.573A1.458 1.458 0 0 1 2 11.543V10h-.25A1.75 1.75 0 0 1 0 8.25v-5.5C0 1.784.784 1 1.75 1ZM1.5 2.75v5.5c0 .138.112.25.25.25h1a.75.75 0 0 1 .75.75v2.19l2.72-2.72a.749.749 0 0 1 .53-.22h3.5a.25.25 0 0 0 .25-.25v-5.5a.25.25 0 0 0-.25-.25h-8.5a.25.25 0 0 0-.25.25Z',
  download:'M2.75 14A1.75 1.75 0 0 1 1 12.25v-2.5a.75.75 0 0 1 1.5 0v2.5c0 .138.112.25.25.25h10.5a.25.25 0 0 0 .25-.25v-2.5a.75.75 0 0 1 1.5 0v2.5A1.75 1.75 0 0 1 13.25 14ZM7.25 7.689V2a.75.75 0 0 1 1.5 0v5.689l1.97-1.969a.749.749 0 1 1 1.06 1.06l-3.25 3.25a.749.749 0 0 1-1.06 0L4.22 6.78a.749.749 0 1 1 1.06-1.06Z',
  upload:'M2.75 14A1.75 1.75 0 0 1 1 12.25v-2.5a.75.75 0 0 1 1.5 0v2.5c0 .138.112.25.25.25h10.5a.25.25 0 0 0 .25-.25v-2.5a.75.75 0 0 1 1.5 0v2.5A1.75 1.75 0 0 1 13.25 14ZM11.78 4.72a.749.749 0 1 1-1.06 1.06L8.75 3.811V9.5a.75.75 0 0 1-1.5 0V3.811L5.28 5.78a.749.749 0 1 1-1.06-1.06l3.25-3.25a.749.749 0 0 1 1.06 0Z',
  back:'M7.78 12.53a.75.75 0 0 1-1.06 0L2.47 8.28a.75.75 0 0 1 0-1.06l4.25-4.25a.751.751 0 0 1 1.042.018.751.751 0 0 1 .018 1.042L4.81 7h7.44a.75.75 0 0 1 0 1.5H4.81l2.97 2.97a.75.75 0 0 1 0 1.06Z',
  forward:'M8.22 2.97a.75.75 0 0 1 1.06 0l4.25 4.25a.75.75 0 0 1 0 1.06l-4.25 4.25a.751.751 0 0 1-1.042-.018.751.751 0 0 1-.018-1.042l2.97-2.97H3.75a.75.75 0 0 1 0-1.5h7.44L8.22 4.03a.75.75 0 0 1 0-1.06Z',
  close:'M3.72 3.72a.75.75 0 0 1 1.06 0L8 6.94l3.22-3.22a.749.749 0 0 1 1.275.326.749.749 0 0 1-.215.734L9.06 8l3.22 3.22a.749.749 0 0 1-.326 1.275.749.749 0 0 1-.734-.215L8 9.06l-3.22 3.22a.751.751 0 0 1-1.042-.018.751.751 0 0 1-.018-1.042L6.94 8 3.72 4.78a.75.75 0 0 1 0-1.06Z',
  lock:'M4 4a4 4 0 0 1 8 0v2h.25c.966 0 1.75.784 1.75 1.75v5.5A1.75 1.75 0 0 1 12.25 15h-8.5A1.75 1.75 0 0 1 2 13.25v-5.5C2 6.784 2.784 6 3.75 6H4Zm8.25 3.5h-8.5a.25.25 0 0 0-.25.25v5.5c0 .138.112.25.25.25h8.5a.25.25 0 0 0 .25-.25v-5.5a.25.25 0 0 0-.25-.25ZM10.5 6V4a2.5 2.5 0 1 0-5 0v2Z',
  user:'M10.561 8.073a6.005 6.005 0 0 1 3.432 5.142.75.75 0 1 1-1.498.07 4.5 4.5 0 0 0-8.99 0 .75.75 0 0 1-1.498-.07 6.004 6.004 0 0 1 3.431-5.142 3.999 3.999 0 1 1 5.123 0ZM10.5 5a2.5 2.5 0 1 0-5 0 2.5 2.5 0 0 0 5 0Z',
  flag:'M3 2.75a.75.75 0 0 1 1.5 0v.5h8.75a.75.75 0 0 1 .64 1.14l-1.97 3.24 1.97 3.23a.75.75 0 0 1-.64 1.14H4.5v2.25a.75.75 0 0 1-1.5 0Zm1.5 2v5.75h7.42l-1.49-2.45a.75.75 0 0 1 0-.78l1.49-2.52Z',
  share:'m7.775 3.275 1.25-1.25a3.5 3.5 0 1 1 4.95 4.95l-2.5 2.5a3.5 3.5 0 0 1-4.95 0 .751.751 0 0 1 .018-1.042.751.751 0 0 1 1.042-.018 1.998 1.998 0 0 0 2.83 0l2.5-2.5a2.002 2.002 0 0 0-2.83-2.83l-1.25 1.25a.751.751 0 0 1-1.042-.018.751.751 0 0 1-.018-1.042Zm-4.69 9.64a1.998 1.998 0 0 0 2.83 0l1.25-1.25a.751.751 0 0 1 1.042.018.751.751 0 0 1 .018 1.042l-1.25 1.25a3.5 3.5 0 1 1-4.95-4.95l2.5-2.5a3.5 3.5 0 0 1 4.95 0 .751.751 0 0 1-.018 1.042.751.751 0 0 1-1.042.018 1.998 1.998 0 0 0-2.83 0l-2.5 2.5a1.998 1.998 0 0 0 0 2.83Z',
  sun:'M8 12a4 4 0 1 1 0-8 4 4 0 0 1 0 8Zm0-1.5a2.5 2.5 0 1 0 0-5 2.5 2.5 0 0 0 0 5Zm5.657-8.157a.75.75 0 0 1 0 1.061l-1.061 1.06a.749.749 0 0 1-1.275-.326.749.749 0 0 1 .215-.734l1.06-1.06a.75.75 0 0 1 1.06 0Zm-9.193 9.193a.75.75 0 0 1 0 1.06l-1.06 1.061a.75.75 0 1 1-1.061-1.06l1.06-1.061a.75.75 0 0 1 1.061 0ZM8 0a.75.75 0 0 1 .75.75v1.5a.75.75 0 0 1-1.5 0V.75A.75.75 0 0 1 8 0ZM3 8a.75.75 0 0 1-.75.75H.75a.75.75 0 0 1 0-1.5h1.5A.75.75 0 0 1 3 8Zm13 0a.75.75 0 0 1-.75.75h-1.5a.75.75 0 0 1 0-1.5h1.5A.75.75 0 0 1 16 8Zm-8 5a.75.75 0 0 1 .75.75v1.5a.75.75 0 0 1-1.5 0v-1.5A.75.75 0 0 1 8 13Zm3.536-1.464a.75.75 0 0 1 1.06 0l1.061 1.06a.75.75 0 0 1-1.06 1.061l-1.061-1.06a.75.75 0 0 1 0-1.061ZM2.343 2.343a.75.75 0 0 1 1.061 0l1.06 1.061a.751.751 0 0 1-.018 1.042.751.751 0 0 1-1.042.018l-1.06-1.06a.75.75 0 0 1 0-1.06Z',
  moon:'M9.598 1.591a.749.749 0 0 1 .785-.175 7.001 7.001 0 1 1-8.967 8.967.75.75 0 0 1 .961-.96 5.5 5.5 0 0 0 7.046-7.046.75.75 0 0 1 .175-.786Zm1.616 1.945a7 7 0 0 1-7.678 7.678 5.499 5.499 0 1 0 7.678-7.678Z',
  caret:'m4.427 7.427 3.396 3.396a.25.25 0 0 0 .354 0l3.396-3.396A.25.25 0 0 0 11.396 7H4.604a.25.25 0 0 0-.177.427Z'
};
const icon=(name,fill=false)=>{
  const key=(name==='like'&&fill)?'likeFilled':name;
  return `<svg aria-hidden="true" viewBox="0 0 16 16" fill="currentColor"><path d="${icons[key]||icons.file}"/></svg>`;
};
const logo=`<svg class="logo" aria-hidden="true" viewBox="0 0 32 32" fill="none"><circle cx="16" cy="16" r="15" fill="currentColor"/><path d="M16 6.2 7.5 11v10L16 25.8 24.5 21V11L16 6.2Z" stroke="var(--bg)" stroke-width="2" stroke-linejoin="round"/><path d="M7.5 11 16 15.8 24.5 11M16 15.8v10" stroke="var(--bg)" stroke-width="1.8" stroke-linejoin="round"/><path d="M11.6 8.6 20.4 13.5v4.8" stroke="#3fb950" stroke-width="2" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
const art=`<svg class="art" viewBox="0 0 190 118" fill="none" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
<ellipse cx="94" cy="105" rx="73" ry="6" fill="var(--edge)" opacity=".48"/>
<path d="M9 62h12M16 55v14m146-42h9m-4-5v10" stroke="#eac54f" stroke-width="3"/>
<circle cx="34" cy="23" r="4" stroke="#4493f8" stroke-width="2"/><circle cx="173" cy="73" r="3.5" fill="#3fb950"/>
<g stroke="var(--muted)" stroke-width="2"><rect x="52" y="18" width="86" height="72" rx="8" fill="var(--sub)"/><path d="M53 34h84"/><circle cx="63" cy="26" r="2" fill="var(--muted)"/><circle cx="71" cy="26" r="2" fill="var(--muted)"/><circle cx="79" cy="26" r="2" fill="var(--muted)"/><path d="m84 52-9 9 9 9m22-18 9 9-9 9m-7-21-8 24" stroke="var(--green-fg)" stroke-width="2.5"/></g></svg>`;

const labels={
  chat:t('全球聊天室','Global chat'),issues:t('议题','Issues'),pulls:t('合并请求','Pull requests'),
  releases:t('发行版','Releases'),code:t('代码','Code'),star:t('星标','Star'),fork:t('派生','Fork'),
  open:t('开启','Open'),closed:t('已关闭','Closed'),merged:t('已合并','Merged'),
  discover:t('发现','Explore'),latest:t('最新','Latest'),mine:t('我的仓库','Repositories'),
  starred:t('星标','Stars'),saved:t('收藏','Saved'),drafts:t('草稿','Drafts'),app:t('应用','App'),skill:t('技能','Skill'),
  workflow:t('工作流','Workflow'),tool:t('工具','Tool'),design:t('设计','Design'),other:t('其他','Other'),
  reserved:t('保留所有权利','All rights reserved'),login:t('登录','Sign in'),register:t('注册','Sign up'),
  new:t('新建仓库','New'),edit:t('编辑草稿','Edit draft'),release:t('发布新版本','New release'),
  account:t('社区账号','Your profile'),community:t('社区','Community'),
  title:t('仓库名称','Repository name'),summary:t('一句话介绍','Description'),
  version:t('版本号','Tag version'),tags:t('话题标签','Topics'),license:t('许可协议','License'),
  body:'README.md',notes:t('版本说明','Release notes'),files:t('附件','Files'),
  discussion:t('讨论','Discussions'),remove:t('删除','Delete'),report:t('举报','Report'),
  signIn:t('请先登录社区。','Sign in to continue.'),incorrect:t('账号或密码有误。','Incorrect username or password.'),
  credentials:t('请检查用户名及密码长度。','Check your username and password length.'),
  conflict:t('作品已在其他页面更新，请保留本页内容后刷新。','This project changed. Copy your edits before reloading.'),
  accountChanged:t('账号已切换，请刷新后重试。','Account changed. Reload to continue.'),
  notFound:t('内容已移除或无权查看。','This content is unavailable.'),
  fileMissing:t('附件已失效，请重新上传。','File unavailable. Please upload again.'),
  hasDraft:t('请先删除关联的私密草稿。','Delete the private draft first.'),
  invalid:t('请检查必填字段和文件名。','Check required fields and filenames.'),
  nameTaken:t('用户名已被占用。','This username is taken.'),versionUsed:t('此版本号已发布，请更换。','This version already exists.'),
  content:t('请填写作品说明或添加附件。','Add a description or attach a file.'),
  tooLarge:t('文件为空或超出大小限制。','File is empty or too large.'),
  quota:t('已超出个人存储额度。','Personal storage quota reached.'),
  rate:t('操作过于频繁，请稍后重试。','Please wait before trying again.'),
  noChanges:t('没有可合并的变更。','No changes to merge.'),
  forbidden:t('你无权执行此操作。','You cannot perform this action.'),
  duplicatePath:t('文件路径重复，请先移除旧文件。','Duplicate file path. Remove the old file first.'),
  incompatibleLicense:t('两边仓库需要使用同一许可协议。','Both repositories must use the same license.'),
  openPull:t('这个派生仓库已有待处理的合并请求。','This fork already has an open pull request.'),
  storageFull:t('暂时没有足够的存储空间，请稍后再上传。','There is not enough storage. Try uploading later.'),
  offline:t('网络已断开。请在重新连接后重试。','You are offline. Reconnect and try again.'),
  timeout:t('等待超时，请检查网络。提交过的内容请先确认是否已保存。','Timed out. Check your connection and any pending changes.'),
  server:t('连接异常，请稍后重试。','Could not complete the request. Please try again.')
};
const size=v=>v<1024?v+' B':v<1048576?(v/1024).toFixed(1)+' KB':(v/1048576).toFixed(1)+' MB';
const date=v=>new Date(v).toLocaleDateString(cleanLang,{year:'numeric',month:'short',day:'numeric'});
const project=id=>'./api/projects/'+encodeURIComponent(id);
const page=(name,params={})=>'#'+name+(Object.keys(params).length?'?'+new URLSearchParams(params):'');
const options=(values,selected)=>values.map(v=>`<option value="${esc(v)}" ${selected===v?'selected':''}>${esc(labels[v]||v)}</option>`).join('');
const avatarChip=(name='')=>`<span class="avatar hue-${(name.charCodeAt(0)||0)%6}" aria-hidden="true">${esc((name[0]||'?').toUpperCase())}</span>`;
let state={},epoch=0,dirty=false,activeHash='',toastTimer,currentRepoHeader=null;
const message=e=>Object.hasOwn(labels,e.message)?labels[e.message]:labels.server;

function isDarkMode(){
  const saved=document.documentElement.dataset.colorMode;
  if(saved==='dark')return true;
  if(saved==='light')return false;
  return window.matchMedia?.('(prefers-color-scheme: dark)').matches===true;
}
function toggleColorMode(){
  const next=isDarkMode()?'light':'dark';
  document.documentElement.dataset.colorMode=next;
  try{localStorage.setItem('cg-color-mode',next)}catch{}
  mast();
}

async function api(path,data,raw=false){
  const opt={cache:'no-store'};
  if(data!==undefined){
    opt.method='POST';
    opt.headers={'Content-Type':raw?'application/octet-stream':'application/json','X-Community-User':state.user?.id||''};
    opt.body=raw?data:JSON.stringify(data);
  }
  const controller=new AbortController();
  const timer=setTimeout(()=>controller.abort(),raw?600000:25000);
  try{
    const res=await fetch(path,{...opt,signal:controller.signal});
    const obj=await res.json().catch(()=>null);
    if(!res.ok||!obj)throw new Error(obj?.error||({429:'rate',413:'tooLarge',507:'storageFull'})[res.status]||'server');
    return obj;
  }catch(e){
    if(controller.signal.aborted)throw Error('timeout');
    if(!navigator.onLine)throw Error('offline');
    throw e;
  }finally{clearTimeout(timer)}
}
function toast(msg){
  clearTimeout(toastTimer);
  $('toast').textContent=msg;$('toast').hidden=false;
  toastTimer=setTimeout(()=>$('toast').hidden=true,2200);
}
function bind(id,fn,event='click'){
  const el=$(id);
  if(!el)return;
  el.addEventListener(event,async ev=>{
    ev.preventDefault();
    if(el.dataset.busy)return;
    const btn=ev.submitter||(el.matches('button')?el:null);
    el.dataset.busy='1';
    if(btn)btn.disabled=true;
    const error=el.querySelector('.error');
    if(error)error.textContent='';
    try{await fn(ev)}
    catch(e){
      if(!el.isConnected)return;
      if(error){error.textContent=message(e);error.scrollIntoView({block:'nearest'})}else toast(message(e));
    }finally{delete el.dataset.busy;if(btn)btn.disabled=false}
  });
}
const leave=t('离开将丢失未保存的更改，继续吗？','Discard your unsaved changes?');
const draftFields=['title','summary','kind','license','body','tags','version','notes'];
const draftPrefix=uid=>'cg-editor-v1:'+uid+':';
const draftKey=(uid,id)=>draftPrefix(uid)+(id||'new');
function readDraft(key){
  try{
    const snapshot=JSON.parse(sessionStorage.getItem(key));
    if(snapshot&&draftFields.every(name=>typeof snapshot.values?.[name]==='string')&&
      Array.isArray(snapshot.files)&&snapshot.files.length<=100&&snapshot.files.every(f=>
        typeof f.name==='string'&&typeof f.id==='string'&&Number.isSafeInteger(f.size)))return snapshot;
  }catch{}
  return null;
}
function forgetDraft(key){try{sessionStorage.removeItem(key)}catch{}}
function clearAccountDrafts(uid){
  if(!uid)return;
  try{
    const prefix=draftPrefix(uid);
    for(const key of Object.keys(sessionStorage))if(key.startsWith(prefix))forgetDraft(key);
  }catch{}
}
function draftPrompt(){
  if(!state.user)return '';
  const snapshot=readDraft(draftKey(state.user.id));
  if(!snapshot)return '';
  return `<aside class="notice resume-draft">${icon('drafts')}<span>${t('此标签页有未提交的仓库','Unsubmitted repository in this tab')}${snapshot.values.title?' · '+esc(snapshot.values.title):''}</span>
    <a href="#new">${t('继续编辑','Resume')}</a></aside>`;
}
const go=hash=>{if(location.hash===hash)route();else location.hash=hash};
const loginLink=(view='login')=>page(view,{next:/^#(?:login|register)/.test(location.hash)?
  new URLSearchParams(location.hash.split('?')[1]).get('next')||'#discover':location.hash||'#discover'});
const back=()=>`<div class="wrap"><div class="crumb"><a href="#discover">${icon('back')} ${t('返回社区','Back to Explore')}</a></div></div>`;

function mast(){
  const contextHtml=currentRepoHeader
    ? `<span class="gh-crumb-sep">/</span><a class="gh-brand-sub" href="${page('latest',{author:currentRepoHeader.author})}">${esc(currentRepoHeader.author)}</a><span class="gh-crumb-sep">/</span><a class="gh-brand-sub" href="${repoURL(currentRepoHeader.id)}">${esc(currentRepoHeader.title)}</a>`
    : `<span class="gh-crumb-sep">/</span><span class="gh-brand-sub">${labels.community}</span>`;
  $('mast').innerHTML=`<a class="gh-brand" href="#discover">${logo}<span>codex go</span></a>${contextHtml}
    <span class="gh-spacer"></span>
    <form class="gh-global-search" id="global-search" role="search">
      ${icon('find')}<input name="q" type="search" aria-label="${t('搜索仓库','Search repositories')}" placeholder="${t('按 / 搜索仓库…','Type / to search')}" maxlength="120"><kbd class="gh-kbd">/</kbd>
    </form>
    <button class="gh-icon-btn gh-mobile-search-btn" id="mobile-search-btn" type="button" title="${t('搜索仓库','Search repositories')}" aria-label="${t('搜索仓库','Search repositories')}" aria-expanded="false">${icon('find')}</button>
    <span class="gh-header-divider"></span>
    <a class="gh-icon-btn" href="#new" title="${t('新建仓库','Create new repository')}" aria-label="${t('新建仓库','Create new repository')}">${icon('plus')}${icon('caret')}</a>
    <a class="gh-icon-btn" href="#chat" ${activeHash==='#chat'?'aria-current="page"':''} title="${labels.chat}" aria-label="${labels.chat}">${icon('chat')}<span class="hide-xs">${t('聊天室','Chat')}</span></a>
    <button class="gh-icon-btn" id="theme-toggle" type="button" title="${t('切换浅色/深色主题','Toggle color theme')}" aria-label="${t('切换主题','Toggle theme')}">${icon(isDarkMode()?'sun':'moon')}</button>
    <button class="gh-icon-btn" id="lang" type="button" title="${t('切换语言','Switch language')}">${t('EN','中文')}</button>
    ${state.user
      ? `<a class="gh-avatar-link" href="#account" title="${esc(state.user.name)}" aria-label="${labels.account}">${avatarChip(state.user.name)}</a>`
      : `<a class="gh-signin-link" href="${loginLink('login')}">${labels.login}</a><a class="gh-signup-btn" href="${loginLink('register')}">${labels.register}</a>`}`;
  bind('theme-toggle',toggleColorMode);
  bind('lang',()=>{
    const url=new URL(location.href);
    url.searchParams.set('lang',zh?'en-US':'zh-CN');
    location.href=url.href;
  });
  bind('global-search',()=>{
    const q=new FormData($('global-search')).get('q')?.toString().trim();
    $('mast')?.classList.remove('search-open');
    $('mobile-search-btn')?.setAttribute('aria-expanded','false');
    go(page('discover',q?{q}:{}));
  },'submit');
  bind('mobile-search-btn',()=>{
    const mastEl=$('mast');
    const open=mastEl.classList.toggle('search-open');
    $('mobile-search-btn').setAttribute('aria-expanded',String(open));
    if(open)$('global-search')?.elements?.q?.focus();
  });
  const footer=$('footer');
  if(footer){
    footer.innerHTML=`<div class="gh-footer-inner">
      <span>© 2026 codex go</span>
      <a href="#discover">${labels.discover}</a>
      <a href="#latest">${labels.latest}</a>
      <a href="#chat">${labels.chat}</a>
      <a href="#new">${t('新建仓库','New repository')}</a>
    </div>`;
  }
}

function auth(view,q){
  const register=view==='register';
  const next=q.get('next')||'#discover';
  const redirect=/^#(?:discover|latest|mine|saved|starred|drafts|account|new|edit|project|chat)(?:\?|$)/.test(next)?next:'#discover';
  const alt=register?'login':'register';
  const intent=redirect.split('?')[0];
  const hint=intent==='#new'?t('登录后继续新建仓库','Sign in to create a repository'):
    intent==='#chat'?t('登录后返回全球聊天室','Sign in to join global chat'):intent==='#project'?t('登录后返回仓库','Sign in to return to the repository'):'';
  $('main').innerHTML=`<div class="wrap"><section class="gh-auth-wrap">
    <div class="gh-auth-logo">${logo}<h1>${register?t('注册 codex go 社区','Create your community account'):t('登录 codex go 社区','Sign in to codex go')}</h1></div>
    <div class="auth-card">
      ${hint?`<p class="intent">${icon('forward')} ${hint}</p>`:''}
      <form class="stack" id="auth" novalidate>
        <label>${t('用户名','Username')}<input name="name" placeholder="${t('例如 maple_26','e.g. maple_26')}" required minlength="3" maxlength="32" autocomplete="username" autocapitalize="none" spellcheck="false"><small class="hint">${t('3–32 位英文字母、数字、下划线或连字符，首位为字母或数字。','3–32 letters, digits, _ or -, starting with a letter or digit.')}</small></label>
        <label for="community-password">${t('密码','Password')}</label>
        <div class="secret-field"><input id="community-password" type="password" name="password" required minlength="10" maxlength="160" autocomplete="${register?'new':'current'}-password"><button type="button" class="quiet" id="reveal" aria-controls="community-password" aria-pressed="false">${t('显示','Show')}</button></div>
        <small class="hint">${register?t('10–160 个字符，请使用独立于应用账号的密码。','Use 10–160 characters, separate from your app password.'):t('社区账号与应用登录账号相互独立。','Community accounts are separate from app accounts.')}</small>
        <span role="alert" class="error"></span><button class="primary wide">${labels[view]}</button>
      </form>
    </div>
    <div class="gh-auth-callout">${register?t('已有社区账号？','Already have an account? '):t('初次来到社区？','New to codex go Community? ')}<a href="${page(alt,{next:redirect})}">${labels[alt]}</a></div>
  </section></div>`;
  bind('reveal',()=>{
    const input=$('community-password'),show=input.type==='password';
    input.type=show?'text':'password';
    $('reveal').textContent=show?t('隐藏','Hide'):t('显示','Show');
    $('reveal').setAttribute('aria-pressed',String(show));
  });
  const authForm=$('auth');
  bind('auth',async ev=>{
    const data=Object.fromEntries(new FormData(authForm));
    data.name=data.name.trim();
    function flag(name,hint){
      authForm.querySelector('.error').textContent=hint;
      authForm.elements.namedItem(name).focus();
    }
    if(!/^[a-zA-Z0-9][a-zA-Z0-9_-]{2,31}$/.test(data.name))
      return flag('name',t('请填写 3–32 位社区用户名，以英文字母或数字开头，只能包含英文字母、数字、下划线和连字符。','Use 3–32 letters, digits, _ or -, starting with a letter or digit.'));
    if(data.password.length<10)return flag('password',t('社区密码至少需要 10 个字符。','Enter at least 10 characters.'));
    const submit=ev.submitter||authForm.querySelector('.primary');
    submit.textContent=register?t('正在注册…','Creating…'):t('正在登录…','Signing in…');
    try{await api('./api/'+view,data)}
    finally{submit.textContent=labels[view]}
    accountSignal();
    if(authForm.isConnected)location.replace(redirect);
    else route();
  },'submit');
}

function account(){
  $('main').innerHTML=back()+`<div class="wrap"><section class="narrow box pad stack">
   <div class="row">${avatarChip(state.user.name)}<div><h2>${esc(state.user.name)}</h2><p class="hint">${t('社区独立账号 · 草稿与收藏仅自己可见','Separate community profile · Drafts & bookmarks are private')}</p></div></div>
   ${['mine','drafts','starred','saved'].map(k=>`<a class="button wide" href="#${k}">${icon(k==='starred'?'like':k)} ${labels[k]}</a>`).join('')}
   <button id="out" class="danger wide">${t('退出登录','Sign out')}</button></section></div>`;
  bind('out',async()=>{
    const uid=state.user.id;
    await api('./api/logout',{});
    clearAccountDrafts(uid);
    accountSignal();
    location.replace('#discover');
  });
}

function tags(r){
  const list=r.tags.split(/[,\s，]+/).filter(Boolean);
  if(!list.length)return '';
  return `<div class="tags">${list.map(tag=>`<a class="pill tag" href="${page('discover',{q:tag})}">${esc(tag)}</a>`).join('')}</div>`;
}

function card(r){
  const draft=!r.published;
  const target=page(draft?'edit':'project',{id:r.id});
  return `<article class="card">
    <div class="card-head">
      <h2>${icon(draft?'lock':'mine')} <a class="repo-owner" href="${page('latest',{author:r.author})}">${esc(r.author)}</a><span class="gh-crumb-sep">/</span><a class="repo-name" href="${target}">${esc(r.title)}</a> <span class="pill">${draft?t('私密','Private'):t('公开','Public')}</span></h2>
      ${draft?'':`<button class="quick-star" id="star-${r.id}" aria-pressed="${!!r.liked}" aria-label="${labels.star} ${esc(r.title)}">${icon('like',r.liked)}<span>${r.liked?t('已星标','Starred'):labels.star}</span><span class="star-sep"></span><span class="count">${r.likes}</span></button>`}
    </div>
    ${r.summary?`<p>${esc(r.summary)}</p>`:''}${tags(r)}
    <div class="meta">
      <span><i class="dot ${esc(r.kind)}"></i>${esc(labels[r.kind]||r.kind)}</span>
      ${draft?`<span>${icon('lock')} ${t('仅自己可见','Private draft')}</span>`:
      `<a href="${target}">${icon('fork')} ${r.forks??0}</a>
      <a href="${repoURL(r.id,'issues')}">${icon('issue')} ${r.issues??0}</a>
      <a href="${repoURL(r.id,'pulls')}">${icon('pull')} ${r.pulls??0}</a>
      <a href="${repoURL(r.id,'discussion')}">${icon('chat')} ${r.discussion}</a>`}
      ${r.license&&r.license!=='reserved'?`<span>${esc(labels[r.license]||r.license)}</span>`:''}
      <span>${esc(r.version)}</span>
      <time>${t('更新于 ','Updated on ')}${date(r.updated)}</time>
    </div>
  </article>`;
}

async function list(view,q,ticket){
  const tabs=['discover','latest','mine',...(state.user?['starred']:[]),'saved','drafts'];
  if(!tabs.includes(view))view='discover';
  q.set('tab',view);
  const {items,more}=await api('./api/projects?'+q);
  if(ticket!==epoch)return;
  const filtered=q.get('q')||q.get('kind')||q.get('author');
  const offset=Math.max(0,parseInt(q.get('offset'))||0);
  const empty={
    drafts:[t('没有私密草稿','No private drafts'),t('随时开始创作，保存后可在这里继续编辑。','Save a draft to pick up where you left off.')],
    starred:[t('还没有星标仓库','No starred repositories'),t('点仓库旁边的星星，方便在这里找回它。','Star a repository to find it here later.')],
    saved:[t('还没有收藏','No saved repositories'),t('在仓库页点收藏，就能在这里找到它。','Bookmark a repository to find it here later.')],
    mine:[t('你的仓库将在这里展示','Your repositories will appear here'),t('创建第一个仓库，分享代码、技能或工作流。','Create your first repository to share code, skills, or workflows.')]
  };
  const info=filtered||offset?[t('未找到匹配的仓库','We couldn’t find any repositories matching your filters'),t('换个关键词或清除筛选后重试。','Try another keyword or clear your filters.')]:
    empty[view]||[t('创建第一个公开仓库','Create the first repository'),t('上传代码、工具或 README，与全球开发者一起协作。','Publish code, skills, or documentation and build with developers worldwide.')];
  const nav=n=>page(view,{...Object.fromEntries(q),offset:n});
  const start=!items.length&&!filtered&&!offset&&['discover','latest'].includes(view);
  const filterLinks=Object.fromEntries(['q','kind','author'].filter(k=>q.get(k)).map(k=>[k,q.get(k)]));
  const withFilters=k=>page(k,filterLinks);
  $('main').innerHTML=`<div class="gh-subhead"><div class="wrap">
    <div class="between title">
      <div><h1>${q.get('author')?`${avatarChip(q.get('author'))} ${esc(q.get('author'))}`:t('全球开源社区','Explore repositories')}</h1></div>
      <a class="button primary" href="#new">${icon('mine')} ${labels.new}</a>
    </div>
    <nav class="tabs browse" aria-label="${t('浏览仓库','Browse repositories')}">${tabs.map(k=>`<a href="${withFilters(k)}" ${view===k?'aria-current="page"':''}>${icon(k==='starred'?'like':k)}${labels[k]}</a>`).join('')}</nav>
  </div></div>
  <div class="wrap"><div class="repo-grid browse-layout"><div>
    <form id="search" class="bar">
      <div class="search">${icon('find')}<input name="q" type="search" aria-label="${t('搜索仓库','Find a repository')}" placeholder="${t('查找仓库、作者或话题…','Find a repository…')}" maxlength="120" value="${esc(q.get('q'))}"></div>
      <select id="filter" name="kind" aria-label="${t('类别','Type')}"><option value="">${t('类别：全部','Type: All')}</option>${options(state.kinds,q.get('kind'))}</select>
      <button>${t('搜索','Search')}</button>
    </form>
    ${filtered?`<div class="bar between"><span>${q.get('author')?'@'+esc(q.get('author')):''} ${q.get('q')?`<code>${esc(q.get('q'))}</code>`:''}</span><a href="#${view}">${icon('close')} ${t('清除筛选','Clear filter')}</a></div>`:''}
    ${!filtered&&!offset&&['drafts','mine','discover'].includes(view)?draftPrompt():''}
    ${start?`<section class="welcome box">
      <div class="welcome-intro"><span class="hero-icon">${icon('mine')}</span>
      <h2>${t('这里还没有公开仓库','No public repositories yet')}</h2>
      <p>${t('先保存一份私密草稿，准备好后再公开代码、技能或说明文档。','Start with a private draft. Publish code, skills, or docs when you are ready.')}</p>
      <a href="#new" class="button primary">${icon('plus')} ${t('创建仓库','Create repository')}</a></div>
      <div class="welcome-chat"><span class="hero-icon">${icon('chat')}</span>
      <h2>${labels.chat}</h2><p>${t('公开消息可以直接阅读，登录社区账号后即可参与实时讨论。','Read public messages or sign in to join the conversation.')}</p>
      <a href="#chat" class="button">${t('进入聊天室','Open chat')} ${icon('forward')}</a></div>
    </section>`:`<section class="box">${items.length?items.map(card).join(''):`<div class="empty">${art}<h2>${info[0]}</h2><p>${info[1]}</p>
      ${filtered||offset?`<a class="button" href="#${view}">${t('查看全部','Show all')}</a>`:
      ['saved','starred'].includes(view)?`<a href="#discover" class="button">${labels.discover} ${icon('forward')}</a>`:
      `<a class="button primary" href="#new">${icon('plus')} ${t('新建仓库','New repository')}</a>`}</div>`}</section>`}
    ${offset||more?`<div class="actions center space">${offset?`<a class="button" href="${nav(Math.max(0,offset-20))}">${t('上一页','Previous')}</a>`:''}${more?`<a class="button" href="${nav(offset+20)}">${t('下一页','Next')}</a>`:''}</div>`:''}
  </div>${exploreAside(items)}</div></div>`;
  if(start)document.querySelector('.browse-layout .chat-card')?.remove();
  for(const r of items)bind('star-'+r.id,async()=>{
    if(!state.user)return go(loginLink());
    const result=await api(project(r.id)+'/like',{active:!r.liked});
    if(ticket!==epoch)return;
    r.liked=result.active;
    if(view==='starred'&&!r.liked){
      if(items.length===1&&offset&&!more)go(nav(Math.max(0,offset-20)));
      else await route(false);
      return;
    }
    const button=$('star-'+r.id);
    button.setAttribute('aria-pressed',String(r.liked));
    button.innerHTML=`${icon('like',r.liked)}<span>${r.liked?t('已星标','Starred'):labels.star}</span><span class="star-sep"></span><span class="count">${result.count}</span>`;
  });
  const active=document.querySelector('.tabs [aria-current]');
  if(active)active.parentElement.scrollLeft=active.offsetLeft-active.parentElement.offsetLeft-25;
  const search=()=>{
    const data=Object.fromEntries([...new FormData($('search'))].map(([k,v])=>[k,v.trim()]).filter(([,v])=>v));
    if(q.get('author'))data.author=q.get('author');
    go(page(view,data));
  };
  bind('search',search,'submit');
  bind('filter',search,'change');
}

function fileRow(f,index){
  const download=index===undefined;
  return `<div class="file">${icon('file')}<div><b>${esc(f.name)}</b>
    <div class="hint">${size(f.size)}${download?' · '+f.downloads+' '+t('次下载','downloads'):''}</div>
    ${download?`<details><summary>SHA-256</summary><span class="mono">${esc(f.digest)}</span></details>`:''}</div>
    ${download?`<a class="button gh-action-btn" href="./api/files/${f.id}" download="${esc(f.name.split('/').at(-1))}">${icon('download')} ${t('下载','Download')}</a>`:
      `<button type="button" class="quiet" id="detach${index}" aria-label="${labels.remove}">${icon('close')}</button>`}
    </div>`;
}

async function removeProject(r,draft){
  const msg=draft?t('永久删除此草稿？','Permanently delete this draft?'):t('永久删除仓库、全部发行版和讨论？','Permanently delete this repository, all releases, and discussions?');
  if(!confirm(msg))return;
  const uid=state.user.id,ticket=epoch;
  await api(project(r.id)+'/delete',{draft,expected:draft?r.draft:r.current});
  forgetDraft(draftKey(uid,r.id));
  if(ticket!==epoch)return;
  dirty=false;
  go(draft?'#drafts':'#mine');
}

async function edit(view,q,ticket){
  let r={kind:'app',license:'reserved',files:[]};
  if(view==='edit'){
    const id=q.get('id');
    r=await api(project(id)+(q.get('new')?'':'?draft=1'));
    if(ticket!==epoch)return;
    if(!r.mine)throw new Error('notFound');
    if(r.published&&r.draft)return go(page('edit',{id}));
    if(r.published){r.version='';r.notes=''}
  }
  const key=draftKey(state.user.id,r.id);
  const base=r.draft||r.current||null;
  const snapshot=readDraft(key);
  const recover=snapshot?.base===base;
  const files=recover?snapshot.files:[...r.files];
  const field=(name,max,rows,required=false)=>{
    const attrs=`name="${name}" maxlength="${max}" ${required?'required':''}`;
    const prompt=['summary','version'].includes(name)?t('（发布必填）',' (required to publish)'):'';
    return `<label>${labels[name]}${required?' *':prompt}${rows?`<textarea ${attrs} rows="${rows}">${esc(r[name])}</textarea>`:`<input ${attrs} value="${esc(r[name])}">`}
      <small id="err-${name}" class="field-error" hidden></small></label>`;
  };
  $('main').innerHTML=back()+`<div class="wrap"><div class="title"><h1>${r.published?labels.release:t('新建仓库','Create a new repository')}</h1>
    <p>${t('草稿仅自己可见。发布后，任何人都可以浏览文件、下载发行版和提 Issue/PR。','Drafts are private. Published releases are public and open for issues, pull requests, and downloads.')}</p></div>
    <form id="editor" class="box pad stack" novalidate>
      <div class="draft-status">${icon('drafts')} <span id="draft-state" role="status"></span>
        <button type="button" class="quiet" id="clear-local" disabled>${t('放弃更改','Discard edits')}</button></div>
      ${field('title',90,0,true)}
      ${field('summary',240,2)}
      <div class="cols">
        <label>${t('类别','Category')}<select name="kind">${options(state.kinds,r.kind)}</select></label>
        <label>${labels.license}<select name="license">${options(state.licenses,r.license)}</select></label>
      </div>
      <div class="box">
        <div class="section actions"><button type="button" id="write" aria-pressed="true">${t('编写','Write')}</button>
        <button type="button" id="preview" aria-pressed="false">${t('预览','Preview')}</button>
        <span class="hint">GitHub Flavored Markdown</span></div>
        <div class="pad" id="compose">${field('body',40000,8)}</div>
        <article class="pad markdown" id="render" hidden></article>
      </div>
      <div class="cols">${field('tags',120,0)}${field('version',40,0)}</div>
      <div class="hint">${t('话题用空格或逗号分隔。版本号不可重复，例如 v1.0.0。','Separate topics with commas or spaces. Use a unique tag version such as v1.0.0.')}</div>
      ${field('notes',5000,3)}
      <div class="stack">
        <h3>${labels.files}</h3>
        <div id="attached"></div>
        <label class="drop">${icon('upload')}${t('选择要上传的文件','Choose files to upload')}
          <small class="hint">${t('最多 100 个附件，每个不超过 ','Up to 100 files, each up to ')}${size(state.maxBytes)}</small>
          <input id="picker" type="file" multiple>
        </label>
        <label class="drop folder-input" hidden>${icon('folder')}${t('上传目录','Upload folder')}
          <small class="hint">${t('保留目录结构。请检查隐藏文件，避免上传凭据。','Folder structure is preserved. Check hidden files for credentials.')}</small>
          <input id="directory" type="file" webkitdirectory multiple>
        </label>
        <div id="progress" class="hint" role="status"></div>
      </div>
      <div class="notice hint">${icon('lock')} ${t('发布需填写简介、版本号，并提供 README 或附件。请确认拥有分享权限，移除密钥和个人信息。','Publishing requires a description, tag version, and either a README or file attachment. Remove secrets and personal data before publishing.')}</div>
      <p class="error" role="alert"></p>
      <div class="actions">
        <button id="publish" class="primary" type="submit">${icon('upload')} ${t('发布仓库','Publish release')}</button>
        <button id="save" type="submit">${icon('lock')} ${t('保存草稿','Save draft')}</button>
        ${r.draft?`<button type="button" id="discard" class="danger">${t('删除草稿','Delete draft')}</button>`:''}
      </div>
    </form></div>`;
  const editor=$('editor');
  const status=$('draft-state');
  const clear=$('clear-local');
  const localNote=t('仅在此标签页暂存。关闭或退出前请保存草稿。','Edits stay in this tab. Save a draft before closing or signing out.');
  const savedNote=t('已在此标签页暂存。关闭或退出前请保存草稿。','Saved in this tab. Save a draft before closing or signing out.');
  let hasEdits=recover;
  status.textContent=localNote;
  if(recover){
    for(const name of draftFields)editor.elements.namedItem(name).value=snapshot.values[name];
    clear.disabled=false;
    status.textContent=t('已恢复本页的更改。关闭或退出前请保存草稿。','Restored edits from this tab. Save a draft to keep them.');
  }
  function clearError(name){
    const note=$('err-'+name);
    if(!note)return;
    note.hidden=true;
    const control=editor.elements.namedItem(name);
    control.removeAttribute('aria-invalid');
    control.removeAttribute('aria-describedby');
  }
  function flag(name,hint){
    if(name==='body'&&$('compose').hidden)$('write').click();
    const control=editor.elements.namedItem(name),note=$('err-'+name);
    note.textContent=hint;
    note.hidden=false;
    control.setAttribute('aria-invalid','true');
    control.setAttribute('aria-describedby',note.id);
    control.focus({preventScroll:true});
    control.scrollIntoView({block:'center'});
  }
  function remember(){
    if(ticket!==epoch||!editor.isConnected)return;
    const values=Object.fromEntries(draftFields.map(name=>[name,editor.elements.namedItem(name).value]));
    const changed=draftFields.some(name=>values[name]!==String(r[name]??''))||
      files.length!==r.files.length||files.some((f,i)=>f.id!==r.files[i]?.id);
    hasEdits=changed;
    clear.disabled=!changed||uploading;
    if(!changed){
      forgetDraft(key);
      dirty=false;
      status.textContent=localNote;
      return;
    }
    try{
      const refs=files.map(({id,name,size})=>({id,name,size}));
      sessionStorage.setItem(key,JSON.stringify({base,values,files:refs}));
      dirty=false;
      if(status.textContent!==savedNote)status.textContent=savedNote;
    }catch{
      forgetDraft(key);
      dirty=true;
      status.textContent=t('浏览器无法暂存，请先保存草稿。','Browser storage unavailable. Save a draft before leaving.');
    }
  }
  editor.oninput=event=>{
    if(!draftFields.includes(event.target.name))return;
    clearError(event.target.name);
    remember();
  };
  bind('clear-local',()=>{
    if(!confirm(t('放弃此标签页中未提交的编辑？','Discard edits from this tab?')))return;
    forgetDraft(key);
    dirty=false;
    route();
  });
  for(const mode of ['write','preview'])bind(mode,()=>{
    const preview=mode==='preview';
    $('compose').hidden=preview;
    $('render').hidden=!preview;
    $('preview').setAttribute('aria-pressed',String(preview));
    $('write').setAttribute('aria-pressed',String(!preview));
    if(preview)$('render').innerHTML=markdown(editor.elements.body.value)||t('暂无内容','Nothing to preview');
  });
  function attached(){
    $('attached').className=files.length?'box':'';
    $('attached').hidden=!files.length;
    $('attached').innerHTML=files.map((f,i)=>fileRow(f,i)).join('');
    files.forEach((f,i)=>bind('detach'+i,()=>{files.splice(i,1);remember();attached()}));
  }
  attached();
  let uploading=false;
  const buttons=Array.from(editor.querySelectorAll('button[type=submit],#discard,#clear-local'));
  const pickers=[$('picker'),$('directory')];
  $('directory').parentElement.hidden=!('webkitdirectory' in $('directory'));
  for(const picker of pickers)bind(picker.id,async()=>{
    const chosen=Array.from(picker.files);
    if(uploading||!chosen.length)return;
    picker.value='';
    const progress=$('progress');
    if(chosen.length+files.length>100)return toast(t('附件上限为 100 个','Up to 100 attachments'));
    if(chosen.some(f=>!f.size||f.size>state.maxBytes))throw Error('tooLarge');
    const paths=chosen.map(f=>f.webkitRelativePath||f.name);
    const combined=[...paths,...files.map(f=>f.name)].map(name=>name.normalize('NFC'));
    if(new Set(combined).size!==combined.length)throw Error('duplicatePath');
    if(picker.id==='directory'&&!confirm(t('确认上传以下文件？','Upload these files?')+'\n\n'+paths.join('\n')))return;
    uploading=true;
    pickers.forEach(p=>p.disabled=true);
    buttons.forEach(b=>b.disabled=true);
    try{
      for(const [index,file] of chosen.entries()){
        if(ticket!==epoch)return;
        progress.textContent=t('上传中 ','Uploading ')+(index+1)+' / '+chosen.length+' · '+file.name;
        const f=await api('./api/files?name='+encodeURIComponent(paths[index]),file,true);
        if(ticket!==epoch)return;
        files.push(f);
        clearError('body');
        remember();
        attached();
      }
    }finally{
      progress.textContent='';
      uploading=false;
      pickers.forEach(p=>p.disabled=false);
      buttons.forEach(b=>b.disabled=false);
      clear.disabled=!hasEdits;
    }
  },'change');
  bind('discard',()=>removeProject(r,true));
  bind('editor',async ev=>{
    if(uploading)return;
    const publish=ev.submitter?.id==='publish';
    const data=Object.fromEntries(new FormData(editor));
    for(const name of draftFields)clearError(name);
    if(!data.title.trim())return flag('title',t('请先填写仓库名称。','Enter a repository name.'));
    if(publish){
      if(!data.summary.trim())return flag('summary',t('请用一句话介绍这个仓库。','Add a short description of this repository.'));
      if(!data.version.trim())return flag('version',t('请填写发布版本号，例如 v1.0.0。','Enter a release version, such as v1.0.0.'));
      if(!data.body.trim()&&!files.length)return flag('body',t('请填写 README 或在下方上传附件。','Write a README or upload a file below.'));
      if(!confirm(t('确认将此版本及其全部附件公开？','Publish this release and all attached files publicly?')))return;
    }
    const locked=editor.querySelectorAll('input,select,textarea,button');
    locked.forEach(el=>el.disabled=true);
    const saved=readDraft(key);
    try{
      const result=await api('./api/projects',{...data,id:r.id,current:r.current,draft:r.draft,files:files.map(f=>f.id),publish});
      if(JSON.stringify(saved)===JSON.stringify(readDraft(key)))forgetDraft(key);
      if(ticket!==epoch)return;
      dirty=false;
      toast(publish?t('已发布','Published'):t('草稿已保存','Draft saved'));
      location.replace(publish?page('project',{id:result.id}):'#drafts');
    }catch(e){
      if(ticket!==epoch)return;
      if(e.message!=='versionUsed')throw e;
      editor.elements.version.disabled=false;
      flag('version',labels.versionUsed);
    }finally{
      locked.forEach(el=>el.disabled=false);
      clear.disabled=!hasEdits;
    }
  },'submit');
}

async function detail(q,ticket){
  const id=q.get('id'),base=project(id);
  const r=await api(base+(q.get('release')?'?release='+encodeURIComponent(q.get('release')):''));
  if(ticket!==epoch)return;
  currentRepoHeader={id:r.id,author:r.author,title:r.title};
  mast();
  let comments=r.comments;
  const post=(action,data)=>api(base+'/'+action,data);
  function signed(){if(state.user)return true;go(loginLink());return false}
  const section=['issues','pulls','discussion','releases'].includes(q.get('tab'))?q.get('tab'):'code';
  const action=(name,symbol,label,active)=>`<button id="${name}" class="gh-action-btn ${active?'active':''}" aria-pressed="${!!active}">${icon(symbol,active)} ${label} <span class="count">${r[name+'s']}</span></button>`;
  const actions=()=>`${action('save','saved',r.saved?t('已收藏','Saved'):t('收藏','Save'),r.saved)}
    ${r.myFork?`<a class="button gh-action-btn" href="${repoURL(r.myFork)}">${icon('fork')} ${t('我的派生','Your fork')}</a>`:
      `<button id="fork" class="gh-action-btn" ${r.mine||r.license==='reserved'?'disabled':''} title="${r.mine?t('自己的仓库','Own repository'):r.license==='reserved'?t('作者保留所有权利','All rights reserved'):labels.fork}">${icon('fork')} Fork <span class="count">${r.forks??0}</span></button>`}
    ${action('like','like',r.liked?t('已星标','Starred'):labels.star,r.liked)}
    <button id="share" class="gh-action-btn" aria-label="${t('复制链接','Copy link')}" title="${t('复制链接','Copy link')}">${icon('share')}</button>
    ${r.mine?`<a class="button primary gh-action-btn" href="${page('edit',{id,new:r.draft?'':'1'})}">${icon('plus')} ${r.draft?labels.edit:labels.release}</a>`:
      `<button id="report" class="quiet gh-action-btn">${icon('flag')} ${labels.report}</button>`}`;
  document.title=`${r.author}/${r.title} · ${labels[section]} · codex go`;
  $('main').innerHTML=`<div class="gh-subhead"><div class="wrap">
    <div class="between repo-head">
      <div class="repository-title">
        <h1>${icon('mine')} <a href="${page('latest',{author:r.author})}">${esc(r.author)}</a><span class="gh-crumb-sep">/</span><a href="${repoURL(id)}">${esc(r.title)}</a> <span class="pill">${t('公开','Public')}</span></h1>
        ${r.parent?`<p class="hint">${t('forked from ','forked from ')}<a href="${repoURL(r.parent.id)}">${esc(r.parent.author)}/${esc(r.parent.title)}</a></p>`:''}
      </div>
      <div id="actions" class="actions">${actions()}</div>
    </div>
    <nav class="tabs repo-tabs" aria-label="${t('仓库','Repository')}">${['code','issues','pulls','discussion','releases'].map(tab=>{
      const count={issues:r.issues,pulls:r.pulls,discussion:r.discussion,releases:r.versions.length}[tab];
      return `<a href="${repoURL(id,tab)}" ${tab===section?'aria-current="page"':''}>${icon(({pulls:'pull',issues:'issue',discussion:'chat'})[tab]||tab)} ${labels[tab]} ${count?`<span class="count">${count}</span>`:''}</a>`;
    }).join('')}</nav>
  </div></div>
  <div class="wrap"><article><div id="repo-content" class="stack">${section==='discussion'?`
    <h2>${labels.discussion} <span class="count">${r.discussion}</span></h2>
    <div id="comments" class="gh-timeline"></div>
    <button id="loadMore" ${comments.length>=r.discussion?'hidden':''}>${t('加载更多讨论','Load more comments')}</button>
    ${state.user?`<form class="box pad stack" id="comment"><label>${t('发表评论','Add a comment')}<textarea class="wide" name="body" rows="4" maxlength="3000" required placeholder="${t('写下你的想法…','Leave a comment…')}" aria-label="${labels.discussion}"></textarea></label>
      <div class="error" role="alert"></div><div class="actions actions-end"><button class="primary">${t('发表评论','Comment')}</button></div></form>`:
      `<div class="notice"><a href="${loginLink()}" class="button primary">${t('登录后参与讨论','Sign in to comment')}</a></div>`}
    `:''}</div></article></div>`;
  const active=document.querySelector('.repo-tabs [aria-current]');
  if(active)active.parentElement.scrollLeft=Math.max(0,active.offsetLeft-active.parentElement.offsetLeft-36);
  const report=async(comment='')=>{
    if(!signed())return;
    const reason=prompt(t('请说明举报原因','Describe the issue'));
    if(!reason?.trim())return;
    await post('report',{comment,reason});
    toast(t('举报已提交','Report submitted'));
  };
  function wireActions(){
    for(const name of ['like','save']){
      const key=name==='like'?'liked':'saved';
      bind(name,async()=>{
        if(!signed())return;
        const result=await post(name,{active:!r[key]});
        if(ticket!==epoch)return;
        r[key]=result.active;
        r[name+'s']=result.count;
        const total=$('likes-count');
        if(total)total.textContent=String(r.likes);
        $('actions').innerHTML=actions();
        wireActions();
      });
    }
    bind('fork',async()=>{
      if(!signed())return;
      if(!confirm(t('将当前最新版本派生到你的公开仓库？','Create a public fork of the latest release?')))return;
      const result=await post('fork',{});
      if(ticket===epoch)go(repoURL(result.id));
    });
    bind('report',()=>report());
    bind('share',async()=>{
      const link=new URL(section==='code'?repoURL(id,section,{...Object.fromEntries(new URLSearchParams(activeHash.split('?')[1])),release:r.release}):activeHash,location.href).href;
      try{await navigator.clipboard.writeText(link);toast(t('链接已复制','Link copied'))}
      catch{prompt(t('复制以下链接','Copy the link below'),link)}
    });
  }
  wireActions();
  if(section==='issues'||section==='pulls')return collaboration(r,section,q,ticket);
  if(section!=='discussion')return repository(r,section,q,ticket);
  function showComments(){
    $('comments').innerHTML=comments.map(c=>`<article class="comment"><div class="section between">
      <div class="row">${avatarChip(c.author)}<a href="${page('latest',{author:c.author})}">${esc(c.author)}</a><span>${t('评论于','commented on')}</span><time>${date(c.created)}</time></div>
      <button class="quiet" id="c${c.id}">${c.mine?labels.remove:labels.report}</button>
      </div><div class="prose">${esc(c.body)}</div></article>`).join('');
    comments.forEach(c=>bind('c'+c.id,async()=>{
      if(!c.mine)return report(c.id);
      if(!confirm(t('删除此评论？','Delete your comment?')))return;
      await post('remove-comment',{comment:c.id});
      if(ticket===epoch)await route(false);
    }));
    $('loadMore').hidden=comments.length>=r.discussion;
  }
  showComments();
  bind('loadMore',async()=>{
    const batch=await api(base+'/comments?offset='+comments.length);
    if(ticket!==epoch)return;
    comments.push(...batch);
    showComments();
    if(batch.length<50)$('loadMore').hidden=true;
  });
  bind('comment',async()=>{
    const body=new FormData($('comment')).get('body');
    await post('comments',{body});
    if(ticket===epoch)await route(false);
  },'submit');
}

const initialContent=$('main').innerHTML;
async function route(reset=true){
  if(dirty&&!confirm(leave)){history.replaceState(null,'',activeHash||'#discover');return}
  dirty=false;
  const ticket=++epoch;
  chatLeave();
  currentRepoHeader=null;
  activeHash=location.hash;
  const [name,query]=activeHash.slice(1).split('?');
  const view=name||'discover';
  const q=new URLSearchParams(query);
  const main=$('main');
  setRouteCleanup(null);
  const loader=$('loading');
  main.setAttribute('aria-busy','true');
  const pending=setTimeout(()=>{
    if(ticket===epoch&&loader)loader.innerHTML=`<span>${t('正在加载…','Loading…')}</span>`;
  },160);
  for(const node of main.children)node.inert=true;
  try{
    const info=await api('./api/me');
    if(ticket!==epoch)return;
    const previous=state.user?.id;
    if(previous&&previous!==info.user?.id){
      clearAccountDrafts(previous);
      main.innerHTML=initialContent;
    }
    main.dataset.view=view;
    state=info;
    chatSession(view,ticket);
    mast();
    document.title=(Object.hasOwn(labels,view)?labels[view]:labels.community)+' · codex go';
    const login=['register','login'].includes(view);
    if(login&&state.user)return location.replace('#account');
    if(login)return auth(view,q);
    if(!state.user&&['new','edit','account','mine','starred','saved','drafts'].includes(view))return location.replace(loginLink());
    if(view==='account')return account();
    if(view==='chat')return chatRoom(ticket);
    if(view==='new'||view==='edit')await edit(view,q,ticket);
    else if(view==='project')await detail(q,ticket);
    else await list(view,q,ticket);
  }catch(e){
    if(ticket!==epoch)return;
    main.innerHTML=back()+`<div class="wrap"><div class="box pad stack"><p role="alert">${esc(message(e))}</p><button id="retry">${t('重试','Try again')}</button></div></div>`;
    bind('retry',()=>route());
  }finally{
    clearTimeout(pending);
    if(ticket===epoch){
      if(loader)loader.replaceChildren();
      main.setAttribute('aria-busy','false');
      if(reset)scrollTo(0,0);
    }
  }
}
function accountSignal(){
  stopWatching();closeAlerts();
  try{localStorage.setItem('community-session',String(Date.now()))}catch{}
}
function verifyAccount(){
  dirty=false;
  $('main').innerHTML=initialContent;
  $('mast').replaceChildren();
  route();
}
window.addEventListener('storage',event=>{if(event.key==='community-session')verifyAccount()});
window.addEventListener('pageshow',event=>{if(event.persisted)verifyAccount()});
$('skip').textContent=t('跳至正文','Skip to content');
$('skip').onclick=ev=>{ev.preventDefault();$('main').focus()};
window.addEventListener('keydown',event=>{
  if(event.key==='/'&&!event.metaKey&&!event.ctrlKey&&!event.altKey&&!event.target.closest('input,textarea,select,[contenteditable]')){
    const local=$('search')?.elements?.q;
    if(local&&local.offsetParent!==null){event.preventDefault();local.focus();return}
    const global=$('global-search')?.elements?.q;
    if(global){
      event.preventDefault();
      if(global.offsetParent===null){
        $('mast')?.classList.add('search-open');
        $('mobile-search-btn')?.setAttribute('aria-expanded','true');
      }
      global.focus();
    }
  }
});
window.addEventListener('hashchange',()=>route());
window.addEventListener('beforeunload',e=>{if(dirty){e.preventDefault();e.returnValue=''}});
route();
