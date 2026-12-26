// Run node scripts/build-watch.mjs after updating the localized story or player.
// --check verifies all committed HTML, video captions and sitemap entries offline.
import { readFileSync, writeFileSync, mkdirSync, existsSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { resolve, dirname } from 'node:path'
import assert from 'node:assert/strict'
import { copy, cues } from './watch-locales.mjs'

const root = fileURLToPath(new URL('../docs/', import.meta.url))
const check = process.argv.includes('--check')
const site = 'https://solnext.app'
const repo = 'https://github.com/chongyangzhang92-hub/codex-go'
const film = '/media/v038/demo-v038-taobao-5090-audit-bargain'
const src = film + '.mp4'
const poster = film + '-poster.png'
const locales = Object.keys(copy)
const link = code => '/watch/' + code + '/'
const codeFor = code => code === 'zh' ? 'zh-Hans' : code
const dir = code => code === 'ar' ? 'rtl' : 'ltr'
const xml = s => s.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;')
const start = [0, 8, 12, 17, 20]
const time = n => '0:' + String(n).padStart(2, '0')
// First upload of the original MP4 to the public Build 1081 release.
const uploaded = '2026-12-19T04:10:39Z'
const alternates = [...locales, 'x-default'].map(code =>
  `<link rel="alternate" hreflang="${codeFor(code)}" href="${site + link(code === 'x-default' ? 'en' : code)}">`).join('\n')

function emit(file, text) {
  const path = resolve(root, file)
  if (check) {
    if (readFileSync(path, 'utf8') !== text) throw Error('Run node scripts/build-watch.mjs to refresh ' + file)
    return
  }
  mkdirSync(dirname(path), { recursive: true })
  writeFileSync(path, text)
}
const entries = []
for (const code of locales) {
  const data = copy[code]
  const { title, headline, subject, intro, context, replay, task, prompt, steps, locale, label } = data
  const [copyTask, copied, share, copyUrl, getApp, demos, language, recorded, notice, manual] = data.actions
  assert.equal(data.actions.length, 10)
  assert.equal(steps.length, start.length - 1)
  const url = site + link(code)
  const lang = codeFor(code)
  const desc = xml(intro)
  const name = xml(title)
  const cover = link(code) + 'share.jpg'
  const home = code === 'pt' ? '/' : '/?lang=' + code
  const chapters = steps.map((s,i) => `<li><a href="${src}#t=${start[i]}" data-at="${start[i]}"><bdi dir="ltr">${time(start[i])}</bdi><span>${xml(s)}</span></a></li>`).join('\n')
  assert.equal(cues[code].length, steps.length)
  const captions = cues[code].map((s,i) => `00:0${time(start[i])}.000 --> 00:0${time(start[i+1]-1)}.900\n${xml(s)}`).join('\n\n')
  const langs = locales.map(l => `<a href="${link(l)}" lang="${codeFor(l)}" hreflang="${codeFor(l)}" dir="${dir(l)}"${l === code ? ' aria-current="page"' : ''}>${copy[l].label}</a>`).join('\n')
  const obj = {
    '@context':'https://schema.org', '@type':'VideoObject', '@id':url+'#video', url,
    name:title, description:intro, thumbnailUrl:site+poster, contentUrl:site+src,
    uploadDate:uploaded, duration:'PT20S', inLanguage:'zh-Hans', caption:cues[code].join(' '),
    publisher:{'@type':'Organization',name:'codex go',url:site+'/'},
    mainEntityOfPage:{'@type':'WebPage','@id':url,inLanguage:lang}
  }
  emit('watch/'+code+'/index.html', `<!doctype html>
<html lang="${lang}" dir="${dir(code)}">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta name="referrer" content="no-referrer">
<title>${name} | codex go</title>
<meta name="description" content="${desc}">
<meta name="robots" content="max-image-preview:large,max-video-preview:-1">
<link rel="canonical" href="${url}">
${alternates}
<link rel="icon" href="/media/codex-go.png">
<meta property="og:type" content="video.other">
<meta property="og:site_name" content="codex go">
<meta property="og:locale" content="${locale}">
<meta property="og:title" content="${name}">
<meta property="og:description" content="${desc}">
<meta property="og:url" content="${url}">
<meta property="og:image" content="${site+cover}">
<meta property="og:image:width" content="1200">
<meta property="og:image:height" content="630">
<meta property="og:image:alt" content="${xml(subject + ' · ' + headline)}">
<meta property="og:video" content="${site+src}">
<meta property="og:video:type" content="video/mp4">
<meta property="og:video:width" content="1080">
<meta property="og:video:height" content="1916">
<meta name="twitter:card" content="summary_large_image">
<meta name="twitter:title" content="${name}">
<meta name="twitter:description" content="${desc}">
<meta name="twitter:image" content="${site+cover}">
<link rel="stylesheet" href="/watch/watch.css">
<script type="application/ld+json">${JSON.stringify(obj).replaceAll('<','\\u003c')}</script>
<script src="/watch/watch.js" defer></script>
</head>
<body>
<header>
<a class="brand" dir="ltr" href="${home}"><img src="/media/codex-go.png" width="34" height="34" alt="">codex go</a>
<details><summary><span aria-hidden="true">◎</span> ${label}</summary><nav aria-label="${language}">${langs}</nav></details>
</header>
<main>
<article>
<div class="heading">
<p class="eyebrow">${xml(subject)}</p>
<h1>${xml(headline)}</h1>
</div>
<figure>
<video id="video" width="1080" height="1916" controls playsinline preload="metadata" aria-label="${name}" poster="${poster}" src="${src}">
<track kind="captions" srclang="${lang}" label="${label}" src="captions.vtt" default>
<a href="${src}">MP4</a></video>
<figcaption>${recorded} · <bdi>Build 1081</bdi> · <bdi>0:20</bdi></figcaption>
</figure>
<div class="story">
<p class="intro">${desc}</p>
<h2>${replay}</h2>
<ol>${chapters}</ol>
<div class="actions">
<a class="primary" href="https://dl.solnext.app/fast/?lang=${code==='zh'?'zh':'en'}">${getApp}</a>
<button id="share" data-fallback="${copyUrl}" hidden>${share}</button>
<a href="/demo.html">${demos}</a>
</div>
</div>
</article>
<section>
<div><h2>${prompt}</h2><p>${xml(context)}</p></div>
<div class="example"><p id="task">${xml(task)}</p><button id="copy" hidden>${copyTask}</button></div>
</section>
<div id="feedback" role="status" data-copied="${copied}" data-manual="${manual}" hidden></div>
</main>
<footer><span>${xml(notice)}</span><a href="${repo}">GitHub ↗</a><a href="${repo}/discussions">Discussions ↗</a></footer>
</body>
</html>
`)
  emit('watch/'+code+'/captions.vtt', 'WEBVTT\n\n'+captions+'\n')
  if (check) for (const asset of [cover, src, poster]) assert.ok(existsSync(root+asset), asset)
  entries.push(`  <url>
    <loc>${url}</loc>
    <video:video>
      <video:thumbnail_loc>${site+poster}</video:thumbnail_loc>
      <video:title>${name}</video:title>
      <video:description>${desc}</video:description>
      <video:content_loc>${site+src}</video:content_loc>
      <video:duration>20</video:duration>
      <video:publication_date>${uploaded}</video:publication_date>
    </video:video>
  </url>`)
}

const base = readFileSync(resolve(root,'sitemap.xml'),'utf8').split('  <!-- Localized video pages -->')[0].split('</urlset>')[0].trimEnd()
emit('sitemap.xml',base+'\n  <!-- Localized video pages -->\n'+entries.join('\n')+'\n</urlset>\n')
console.log(locales.length, 'localized pages, caption tracks and sitemap records', check ? 'verified' : 'written')
