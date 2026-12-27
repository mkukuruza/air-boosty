'use strict';

const $ = selector => document.querySelector(selector);
const menu = $('.hamburger');
const nav = $('#nav');
function toggleMenu(open) {
  menu.setAttribute('aria-expanded', String(open));
  nav.classList.toggle('open', open);
}
menu.addEventListener('click', event => {
  toggleMenu(!nav.classList.contains('open'));
  if (!event.detail && nav.classList.contains('open')) nav.querySelector('a').focus();
});
document.addEventListener('click', event => {
  if (!menu.contains(event.target)) toggleMenu(false);
});
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && nav.classList.contains('open')) {
    toggleMenu(false);
    menu.focus();
  }
});
$('.mast').addEventListener('focusout', event => {
  if (event.relatedTarget && !event.currentTarget.contains(event.relatedTarget)) toggleMenu(false);
});

const proof = $('#open-proof');
const results = $('#results');
function showProof(open) {
  results.hidden = !open;
  proof.setAttribute('aria-expanded', String(open));
}
proof.setAttribute('aria-controls', results.id);
proof.setAttribute('role', 'button');
showProof(location.hash === '#results' || location.hash === '#tests');
proof.addEventListener('click', event => {
  event.preventDefault();
  showProof(results.hidden);
  if (!results.hidden && results.getBoundingClientRect().bottom > innerHeight) {
    $('#tests').scrollIntoView({block: 'start'});
  }
});
proof.addEventListener('keydown', event => {
  if (event.key === ' ') {
    event.preventDefault();
    proof.click();
  }
});
$('a[href="#tests"]').addEventListener('click', () => showProof(true));
// A link can point straight to a closed question, including on the first page load.
function revealAnswer(hash) {
  const item = document.getElementById(hash.slice(1));
  if (item?.closest('#results') || hash === '#tests') showProof(true);
  if (item?.matches('details')) {
    item.open = true;
    item.querySelector('summary').focus({preventScroll: true});
    item.scrollIntoView({block: 'start'});
  }
}
for (const link of document.querySelectorAll('a[href^="#"]')) {
  if (document.getElementById(link.hash.slice(1))?.matches('details')) {
    link.addEventListener('click', () => revealAnswer(link.hash));
  }
}
window.addEventListener('hashchange', () => revealAnswer(location.hash));
if (location.hash) revealAnswer(location.hash);

const demos = [...document.querySelectorAll('.screens details')];
for (const step of demos) {
  const summary = step.querySelector('summary');
  summary.addEventListener('click', event => {
    manual();
    if (step.open) { event.preventDefault(); return; }
    for (const other of demos) other.open = false;
    step.open = true;
    event.preventDefault();
    if (summary.getBoundingClientRect().top < 0) summary.scrollIntoView({block: 'start'});
  });
  summary.addEventListener('keydown', event => {
    if (!['ArrowUp', 'ArrowDown', 'ArrowLeft', 'ArrowRight'].includes(event.key)) return;
    event.preventDefault();
    const index = (demos.indexOf(step) + (['ArrowDown', 'ArrowRight'].includes(event.key) ? 1 : -1) + demos.length) % demos.length;
    const next = demos[index].querySelector('summary');
    next.focus({preventScroll:true});
    next.click();
  });
}

const viewer = $('#viewer');
const video = viewer.querySelector('video');
const nextFilm = viewer.querySelector('.next-film');
const remoteFilm = $('.intro [data-play]');
const chatFilm = $('.tour [data-play]');
function loadFilm(link) {
  const other = link === chatFilm ? remoteFilm : chatFilm;
  $('#viewer-title').textContent = link.dataset.play;
  video.setAttribute('aria-label', link.dataset.play + '. Без звука');
  video.src = link.href;
  nextFilm.textContent = other.dataset.play + ' →';
  nextFilm.onclick = () => {
    loadFilm(other);
    video.focus({preventScroll:true});
    video.play().catch(() => {});
  };
}
const image = viewer.querySelector('img');
if (typeof viewer.showModal === 'function') {
  for (const link of document.querySelectorAll('[data-play], .shot')) {
    link.setAttribute('aria-haspopup', 'dialog');
    link.addEventListener('click', event => {
      if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) return;
      event.preventDefault();
      const film = link.hasAttribute('data-play');
      video.hidden = !film;
      image.hidden = film;
      nextFilm.hidden = !film;
      if (film) {
        loadFilm(link);
      } else {
        $('#viewer-title').textContent = link.closest('details').querySelector('summary').textContent;
        image.src = link.href;
        image.alt = link.querySelector('img').alt;
      }
      viewer.querySelector('p').textContent = film
        ? 'Android TV · Тестовые данные · Без звука'
        : 'Снимок из эмулятора Android TV с тестовыми данными.';
      viewer.showModal();
      if (film) video.play().catch(() => { /* Native controls remain available. */ });
    });
  }
  viewer.addEventListener('click', event => {
    if (event.target === viewer) viewer.close();
  });
  viewer.addEventListener('close', () => {
    video.pause();
    if (video.hasAttribute('src')) {
      video.removeAttribute('src');
      video.load();
    }
    image.removeAttribute('src');
  });
}
document.documentElement.classList.add('js');

// A single pass through the four real screens. Manual selection always wins.
const motion = matchMedia('(prefers-reduced-motion: reduce)');
const cycle = $('#cycle');
const tour = $('.tour-body');
const duration = 7500;
let timer;
let autoStarted = false;
let visible = false;
function stopTour() {
  clearTimeout(timer);
  timer = null;
  cycle.textContent = 'Автопоказ';
  cycle.classList.remove('playing');
  for (const step of demos) step.classList.remove('reading');
}
function advance(index) {
  if (index >= demos.length || document.hidden || !visible || viewer.open) {
    stopTour();
    return;
  }
  for (const [position, step] of demos.entries()) {
    step.open = position === index;
    step.classList.toggle('reading', step.open);
  }
  cycle.textContent = 'Остановить показ';
  cycle.classList.add('playing');
  timer = setTimeout(() => advance(index + 1), duration);
}
cycle.hidden = false;
cycle.addEventListener('click', () => {
  if (timer) return stopTour();
  visible = true;
  autoStarted = true;
  const index = demos.findIndex(step => step.open);
  advance(index < 0 || index === demos.length - 1 ? 0 : index + 1);
});
function manual() { autoStarted = true; stopTour(); }
for (const event of ['pointerdown', 'keydown', 'focusin']) {
  $('.screens').addEventListener(event, manual);
}
document.addEventListener('visibilitychange', () => { if (document.hidden) stopTour(); });
if ('IntersectionObserver' in window) {
  new IntersectionObserver(([entry]) => {
    visible = entry.isIntersecting;
    if (!visible) stopTour();
    else if (!motion.matches && !autoStarted && innerWidth > 760 && entry.intersectionRatio >= .65) {
      autoStarted = true;
      advance(0);
    }
  }, {threshold:[0,.65]}).observe(tour);
}
motion.addEventListener?.('change', stopTour);

if (!motion.matches) {
  for (const link of nav.querySelectorAll('a')) {
    const label = document.createElement('span');
    label.textContent = link.textContent;
    label.dataset.copy = link.textContent;
    link.setAttribute('aria-label', link.textContent);
    link.replaceChildren(label);
  }
}
for (const panel of document.querySelectorAll('.bench,.files,.stage')) {
  let frame = 0;
  panel.addEventListener('pointermove', event => {
    if (event.pointerType !== 'mouse' || frame || motion.matches) return;
    frame = requestAnimationFrame(() => {
      frame = 0;
      const rect = panel.getBoundingClientRect();
      panel.style.setProperty('--mx', (event.clientX - rect.left) + 'px');
      panel.style.setProperty('--my', (event.clientY - rect.top) + 'px');
    });
  });
}

// Compare only the selected local file with the three signed APKs for this release.
const verifier = $('.verify');
if (verifier && window.crypto?.subtle && window.File?.prototype.arrayBuffer) {
  const input = verifier.querySelector('input');
  const output = verifier.querySelector('output');
  const builds = [...document.querySelectorAll('.files a[data-sha256]')];
  verifier.hidden = false;
  input.addEventListener('change', async () => {
    const file = input.files[0];
    if (!file) return;
    output.value = 'Проверяем файл…';
    const build = builds.find(link => Number(link.dataset.bytes) === file.size);
    const mismatch = 'Файл не совпадает ни с одним APK версии 1.1.0. Скачайте его заново по ссылке на этой странице.';
    if (!build) { output.value = mismatch; return; }
    try {
      const digest = await crypto.subtle.digest('SHA-256', await file.arrayBuffer());
      if (input.files[0] !== file) return;
      const hex = Array.from(new Uint8Array(digest), b => b.toString(16).padStart(2, '0')).join('');
      output.value = hex === build.dataset.sha256
        ? 'Файл совпадает с Air Boosty 1.1.0 для ' + build.querySelector('code').textContent + '.'
        : mismatch;
    } catch {
      if (input.files[0] === file) output.value = 'Браузеру не удалось прочитать файл. Попробуйте ручную проверку ниже.';
    }
  });
}
