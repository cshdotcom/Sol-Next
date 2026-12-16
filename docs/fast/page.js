import {createDownload} from './engine.js';

const el = id => document.getElementById(id);
const size = el('progress').max;
// The published filename remains the cache key and the server path used for resume.
const filename = el('save').download;
const saveAs = filename.replace(/^Sol-Next-/, 'codex-go-');
el('save').download = saveAs;
el('direct').download = saveAs;
const mib = n => (n / 1048576).toFixed(1);
const total = mib(size) + ' MiB';
const params = new URLSearchParams(location.search);
let zh = (params.get('lang') || navigator.language || 'zh').toLowerCase().startsWith('zh');
let state = {phase:'idle', loaded:0}, blob, pending = false;
const t = (a,b) => zh ? a : b;
const downloadIcon = el('icon').getAttribute('d');
const pauseIcon = 'M6 4h4v16H6zM14 4h4v16h-4z';
const supported = () => state.phase !== 'unsupported';
function title() {
  document.documentElement.lang = zh ? 'zh-CN' : 'en';
  document.title = t('codex go · 高速下载','codex go · Android');
  el('heading').textContent = t('codex go 高速下载','codex go for Android');
  document.querySelectorAll('[data-lang]').forEach(node => {
    node.hidden = node.dataset.lang !== (zh ? 'zh' : 'en');
  });
  el('notes').textContent = t('更新说明','Release notes');
  el('mirror').textContent = t('GitHub 备用下载','GitHub mirror');
  el('language').textContent = t('English','中文');
  el('language').hidden = false;
  el('save').textContent = t('保存安装包','Save APK');
  el('clear').textContent = t('清除缓存','Clear cache');
  el('direct').textContent = t('直接下载','Direct download');
}
function warning(msg) {
  if (zh && msg) return msg;
  if (/校验失败/.test(msg)) return 'Verification failed. The corrupted data was removed. Please retry.';
  if (/其他页面/.test(msg)) return 'Pause this download in the other tab first.';
  if (/空间|读写/.test(msg)) return 'Free up storage or use the direct link.';
  if (/分片|找不到/.test(msg) && !/连接中断/.test(msg)) return 'The server could not deliver a valid section. Use the direct link.';
  return t('连接中断，请重试或使用直接下载。','Connection interrupted. Retry or use the direct link.');
}
function paint() {
  const {phase, loaded, speed, message = ''} = state;
  const active = phase === 'running', checking = phase === 'verifying', done = phase === 'ready';
  const pct = Math.min(100, Math.floor(loaded * 100 / size));
  const cached = loaded === size;
  const label = {
    idle: loaded ? t('上次进度','Saved progress') : t('安装包大小','File size'),
    running: t('正在下载','Downloading') + ' · ' + pct + '%',
    verifying: t('正在校验','Verifying') + (message.match(/ \d+%/)?.[0] || ''),
    paused: t('已暂停','Paused'), ready: t('SHA-256 校验通过','SHA-256 verified'),
    error: t('下载未完成','Download incomplete'), unsupported: t('安装包大小','File size')
  }[phase];
  if (el('phase').textContent !== label) el('phase').textContent = label;
  el('progress').value = loaded;
  el('amount').textContent = (loaded && !cached ? mib(loaded) + ' / ' : '') + total;
  el('telemetry').hidden = !active;
  const secs = speed > 0 ? Math.ceil((size - loaded) / speed) : 0;
  el('rate').textContent = speed > 0 ? (speed < 104858 ? Math.round(speed/1024)+' KiB/s' : mib(speed)+' MiB/s') : t('连接中…','Connecting…');
  const interval = secs >= 60 ? Math.ceil(secs/60) + t(' 分钟',' min') : secs + t(' 秒',' s');
  el('eta').textContent = secs ? t('约剩 ' + interval,'~' + interval + ' left') : '';
  el('control').hidden = !supported() || done;
  el('control').disabled = pending || checking;
  el('icon').setAttribute('d',active ? pauseIcon : downloadIcon);
  el('action').textContent = active ? t('暂停','Pause') : checking ? t('校验中…','Verifying…') :
     cached ? t('校验并保存','Verify APK') : loaded ? t('继续下载','Resume') : phase === 'error' ? t('重试','Retry') : t('高速下载','Fast download');
  el('direct').className = supported() ? 'secondary' : 'primary';
  el('clear').hidden = !loaded || active || checking;
  el('clear').disabled = pending;
  el('save').hidden = !done;
  el('hint').textContent =
    done ? t('校验通过。点击保存后，在下载列表中打开安装包。','Save the verified APK, then open it from your downloads.') :
    checking ? t('正在本机核对整个安装包，请保持页面打开。','Checking the entire APK on this device. Keep this page open.') :
    active ? (message ? t(message,'Server busy. Resuming shortly.') : t('请保持页面打开。中断后可用同一浏览器续传。','Keep this page open. Resume in the same browser if interrupted.')) :
    !supported() ? t('当前浏览器不支持分片存储，请直接下载。','This browser does not support local file storage. Use the direct link.') :
    phase === 'error' ? warning(message) :
    cached ? t('文件已缓存，校验后即可保存。','Your file is cached. Verify it before saving.') :
    loaded ? t('已保留下载进度，继续时只下载缺少的分片。','Progress saved. Only missing sections will be downloaded.') :
    t('多路并行，支持断点续传和整包校验。使用移动数据可能产生流量费。','Parallel transfers, resume and file verification. Mobile data charges may apply.');
}
function update(s) {
  pending = false;
  state = s;
  if (blob) { URL.revokeObjectURL(blob); blob = null; el('save').removeAttribute('href'); }
  if (s.phase === 'ready') {
    blob = URL.createObjectURL(s.file);
    el('save').href = blob;
  }
  paint();
}
function init() {
  title();
  const engine = createDownload({url: new URL('./'+filename, location.href).href, name:filename,
    size, sha256:el('hash').textContent.trim(), onState:update});
  el('control').onclick = () => {
    pending = true;
    el('control').disabled = true;
    if (state.phase === 'running') engine.pause();
    else engine.start();
  };
  el('clear').onclick = () => {
    if (!confirm(t('要清除本次下载的缓存吗？已保存到下载目录的文件会保留。','Clear the cached parts? Files in Downloads will be kept.'))) return;
    pending = true;
    el('control').disabled = el('clear').disabled = true;
    engine.clear();
  };
  el('language').onclick = () => {
    zh = !zh;
    params.set('lang',zh ? 'zh' : 'en');
    history.replaceState(null,'','?'+params);
    title();
    paint();
  };
}
if (location.hostname === 'solnext.app' || location.hostname.endsWith('.github.io')) {
  location.replace('https://dl.solnext.app/fast/'+location.search+location.hash);
} else {
  init();
}
