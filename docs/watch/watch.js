const player = document.querySelector('video')
const chapters = [...document.querySelectorAll('[data-at]')]
const menu = document.querySelector('details')
const feedback = document.getElementById('feedback')
const share = document.getElementById('share')
const copy = document.getElementById('copy')
const url = document.querySelector('[rel=canonical]').href
const requested = new URLSearchParams(location.search).get('t')
let shareUrl = url
let timer

function selectChapter(link) {
  const at = link.dataset.at
  player.currentTime = Number(at)
  shareUrl = at === '0' ? url : url + '?t=' + at
  for (const item of menu.querySelectorAll('a')) item.search = new URL(shareUrl).search
}

const initial = chapters.find(link => link.dataset.at === requested)
if (initial) {
  if (player.readyState >= 1) selectChapter(initial)
  else player.addEventListener('loadedmetadata', () => selectChapter(initial), { once: true })
}

// Without JS each timestamp opens the original video at the same position.
for (const link of chapters) {
  link.href = location.pathname + (link.dataset.at === '0' ? '' : '?t=' + link.dataset.at)
  link.addEventListener('click', e => {
    if (e.metaKey || e.altKey || e.ctrlKey || e.shiftKey || e.button) return
    e.preventDefault()
    selectChapter(link)
    history.replaceState(null, '', link.href)
    player.scrollIntoView({ block: 'nearest' })
    player.play().catch(() => player.focus())
  })
}
player.addEventListener('timeupdate', () => {
  const current = chapters.filter(link => Number(link.dataset.at) <= player.currentTime).pop()
  for (const link of chapters) {
    if (link === current) link.setAttribute('aria-current', 'time')
    else link.removeAttribute('aria-current')
  }
})
document.addEventListener('click', e => {
  if (!menu.contains(e.target)) menu.open = false
  if (e.target !== share && e.target !== copy && !feedback.contains(e.target)) feedback.hidden = true
})
document.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    if (menu.open) menu.querySelector('summary').focus()
    feedback.hidden = true
    menu.open = false
  }
})
async function put(text) {
  clearTimeout(timer)
  try {
    await navigator.clipboard.writeText(text)
    feedback.textContent = feedback.dataset.copied
    feedback.hidden = false
    timer = setTimeout(() => { feedback.hidden = true }, 2300)
  } catch {
    const field = document.createElement('textarea')
    field.readOnly = true
    field.value = text
    field.setAttribute('aria-label', feedback.dataset.manual)
    feedback.replaceChildren(feedback.dataset.manual, field)
    feedback.hidden = false
    field.focus()
    field.select()
  }
}
if (!navigator.share) share.textContent = share.dataset.fallback
share.hidden = copy.hidden = false
copy.addEventListener('click', () => put(document.getElementById('task').textContent))
share.addEventListener('click', async () => {
  if (navigator.share) {
    try { await navigator.share({ title: document.title, url: shareUrl }); return }
    catch (e) { if (e.name === 'AbortError') return }
  }
  await put(shareUrl)
})
