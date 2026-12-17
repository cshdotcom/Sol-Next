(() => {
  const strip = document.getElementById('live-demos');
  if (!strip) return;
  const track = strip.querySelector('.demo-scroll');
  const controls = strip.querySelector('.demo-actions');
  const [previous, next] = controls.querySelectorAll('button');
  const labels = {
    en: ['Previous demos', 'Next demos'], zh: ['上一组演示', '下一组演示'],
    ja: ['前のデモ', '次のデモ'], ko: ['이전 데모', '다음 데모'],
    ar: ['العروض السابقة', 'العروض التالية'], es: ['Demos anteriores', 'Demos siguientes'],
    fr: ['Démos précédentes', 'Démos suivantes'], de: ['Vorherige Demos', 'Nächste Demos']
  };
  function update() {
    const max = track.scrollWidth - track.clientWidth;
    controls.hidden = max < 2;
    previous.disabled = Math.abs(track.scrollLeft) < 3;
    next.disabled = Math.abs(track.scrollLeft) >= max - 3;
  }
  function translate() {
    const lang = document.documentElement.lang.split('-')[0];
    const words = labels[lang] || labels.en;
    previous.setAttribute('aria-label', words[0]);
    next.setAttribute('aria-label', words[1]);
    update();
  }
  controls.addEventListener('click', event => {
    const step = Number(event.target.dataset.step);
    if (!step) return;
    const delta = Math.abs(track.children[1].offsetLeft - track.children[0].offsetLeft);
    const count = Math.max(1, Math.floor((track.clientWidth + 12) / delta));
    const rtl = getComputedStyle(track).direction === 'rtl';
    track.scrollBy({left: step * count * delta * (rtl ? -1 : 1),
      behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'instant' : 'smooth'});
  });
  track.addEventListener('scroll', update, {passive: true});
  new ResizeObserver(update).observe(track);
  new MutationObserver(translate).observe(document.documentElement, {attributes:true, attributeFilter:['lang','dir']});
  translate();
})();
