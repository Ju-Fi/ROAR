/* op-reader: small progressive enhancements. Every page reads fine without it. */
(function () {
  'use strict';

  /* ---------- pure helpers (also exercised from node) ---------- */

  function looksLikeAddress(q) {
    var s = String(q).trim();
    return /^https?:\/\/\S+$/i.test(s) ||
      /^([\p{L}\p{N}-]+\.)+\p{L}{2,}(\/\S*)?$/u.test(s);
  }

  function parsePosition(s) {
    var m = /^(\d+):(\d+)$/.exec(s || '');
    return m ? { block: Number(m[1]), offset: Number(m[2]) } : null;
  }

  // Offset is in thousandths of the block's height, so it survives reflow.
  function positionAt(boxes, top) {
    for (var i = 0; i < boxes.length; i++) {
      var box = boxes[i];
      if (box.bottom > top) {
        var share = box.bottom > box.top ? (top - box.top) / (box.bottom - box.top) : 0;
        return i + ':' + Math.round(1000 * Math.min(1, Math.max(0, share)));
      }
    }
    return boxes.length ? (boxes.length - 1) + ':1000' : '0:0';
  }

  function readFraction(top, height, viewport) {
    if (height <= 0) return 1;
    return Math.min(1, Math.max(0, (viewport - top) / height));
  }

  // Keeps a popover under its anchor but inside the viewport; above if no room.
  function placePopover(anchor, size, view) {
    var margin = 12;
    var left = Math.max(margin, Math.min(anchor.left, view.width - size.width - margin));
    var below = anchor.bottom + 6;
    var above = anchor.top - size.height - 6;
    var top = below + size.height > view.height && above >= 0 ? above : below;
    return { left: left, top: top };
  }

  // Returns a function that hands out "is this still the newest request?" checks.
  function latest() {
    var seq = 0;
    return function () {
      var mine = ++seq;
      return function () { return mine === seq; };
    };
  }

  function ruleLead(field) {
    return field === 'words' ? 'only show posts' : 'hide posts';
  }

  if (typeof module !== 'undefined') {
    module.exports = {
      looksLikeAddress: looksLikeAddress, parsePosition: parsePosition,
      positionAt: positionAt, readFraction: readFraction,
      placePopover: placePopover, latest: latest, ruleLead: ruleLead
    };
  }
  if (typeof document === 'undefined') return;

  /* ---------- small DOM and network helpers ---------- */

  function $(sel, root) { return (root || document).querySelector(sel); }
  function $$(sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }

  function el(tag, attrs, children) {
    var node = document.createElement(tag);
    Object.keys(attrs || {}).forEach(function (k) {
      if (attrs[k] !== undefined && attrs[k] !== null) node.setAttribute(k, attrs[k]);
    });
    (children || []).forEach(function (c) {
      node.appendChild(typeof c === 'string' ? document.createTextNode(c) : c);
    });
    return node;
  }

  function button(label, onClick, cls) {
    var b = el('button', { type: 'button', 'class': cls }, [label]);
    b.addEventListener('click', onClick);
    return b;
  }

  function post(url, body, raw) {
    return fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': raw ? 'text/x-opml' : 'application/json' },
      body: raw ? body : JSON.stringify(body || {})
    }).then(function (res) {
      return res.json().catch(function () { return {}; }).then(function (data) {
        if (!res.ok) throw new Error(data.error || 'That didn’t work.');
        return data;
      });
    });
  }

  function toast(message, actions, sticky) {
    var box = el('div', { 'class': 'toast' }, [el('p', {}, [message])]);
    (actions || []).forEach(function (a) {
      box.appendChild(button(a[0], function () { box.remove(); a[1](); }));
    });
    $('#toasts').replaceChildren(box);
    if (!sticky) setTimeout(function () { box.remove(); }, 7000);
    return box;
  }

  function complain(err) {
    toast(err && err.message && !(err instanceof TypeError) ? err.message : 'Couldn’t reach op-reader.');
  }

  // Re-render the current page and swap the content, keeping the scroll place.
  function refresh() {
    return fetch(location.href).then(function (res) { return res.text(); }).then(function (text) {
      var next = new DOMParser().parseFromString(text, 'text/html').getElementById('main');
      $('#main').replaceChildren.apply($('#main'), Array.prototype.slice.call(next.childNodes));
    });
  }

  /* ---------- ☺ ☹ and suggested rules ---------- */

  function setFaces(postId, rating) {
    $$('.faces[data-post="' + postId + '"] .face').forEach(function (b) {
      b.setAttribute('aria-pressed', String(Number(b.dataset.rate) === rating));
    });
  }

  function offerRule(near, suggestion) {
    var host = near.closest('.row') || near.parentNode;
    var box = el('div', { 'class': 'toast', role: 'status' }, [el('p', {}, [suggestion.text])]);
    var rule = {
      'feed-id': suggestion['feed-id'], field: suggestion.field,
      op: suggestion.op, value: suggestion.value
    };
    box.appendChild(button('Filter those', function () {
      post('/api/rules', rule).then(function () {
        box.remove();
        toast('Filtered. You can change this on the blog’s page.');
        // The reader stays put; lists show the result at once.
        if (!$('[data-reader]')) return refresh();
      }).catch(complain);
    }));
    box.appendChild(button('No thanks', function () {
      box.remove();
      post('/api/suggestions/dismiss', rule).catch(complain);
    }, 'quiet'));
    $$('.toast', host).forEach(function (t) { t.remove(); });
    host.appendChild(box);
  }

  function rate(face) {
    var wrap = face.closest('.faces');
    var id = wrap.dataset.post;
    var pressed = face.getAttribute('aria-pressed') === 'true';
    var rating = pressed ? 0 : Number(face.dataset.rate);
    var before = $$('.face[aria-pressed="true"]', wrap).map(function (b) { return Number(b.dataset.rate); })[0] || 0;
    setFaces(id, rating);
    post('/api/post/' + id + '/rate', { rating: rating }).then(function (data) {
      var host = face.closest('.row') || wrap.parentNode;
      $$('.toast', host).forEach(function (t) { t.remove(); });
      if (data.suggestion) offerRule(face, data.suggestion);
    }).catch(function (err) {
      setFaces(id, before);
      complain(err);
    });
  }

  /* ---------- shelves ---------- */

  function toggleTile(tile) {
    var open = tile.getAttribute('aria-expanded') !== 'true';
    $$('.tile[aria-expanded="true"]').forEach(function (t) {
      t.setAttribute('aria-expanded', 'false');
      document.getElementById(t.getAttribute('aria-controls')).hidden = true;
    });
    tile.setAttribute('aria-expanded', String(open));
    document.getElementById(tile.getAttribute('aria-controls')).hidden = !open;
  }

  /* ---------- levels ---------- */

  // Keeps the select's options in step: an "auto" blog shows that first, so
  // that picking the level it already has still counts as choosing it.
  function showLevel(select, level, auto) {
    $$('option[value="auto"]', select).forEach(function (o) { o.remove(); });
    select.value = level;
    var option = el('option', { value: 'auto' }, [auto ? 'auto' : 'let op-reader decide']);
    if (auto) {
      select.insertBefore(option, select.firstChild);
      select.value = 'auto';
    } else {
      select.appendChild(option);
    }
  }

  // Moves the chip straight away and puts it back if the server says no.
  function setLevel(select, level) {
    var id = select.dataset.levelFor;
    var chip = select.closest('.chip');
    if (!chip) {
      post('/api/feed/' + id + '/level', { level: level }).then(refresh).catch(function (err) {
        complain(err);
        return refresh();
      });
      return;
    }
    var from = chip.closest('.level');
    var next = chip.nextElementSibling;
    var wasAuto = chip.classList.contains('auto');
    var auto = level === 'auto';
    // Handing back control of a "sometimes" blog lifts it to "bangers".
    var target = !auto ? level : from.dataset.level === 'sometimes' ? 'bangers' : from.dataset.level;
    var to = $('.level[data-level="' + target + '"]');
    chip.classList.toggle('auto', auto);
    if (to !== from) $('.chips', to).appendChild(chip);
    showLevel(select, target, auto);
    post('/api/feed/' + id + '/level', { level: level }).catch(function (err) {
      chip.classList.toggle('auto', wasAuto);
      $('.chips', from).insertBefore(chip, next);
      showLevel(select, from.dataset.level, wasAuto);
      toast('Couldn’t save that, so it’s back where it was. ' + err.message);
    });
  }

  function startDrag(down) {
    var chip = down.target.closest('.chip');
    if (!chip || down.button !== 0 || down.target.closest('select')) return;
    // On touch only the grip drags, so the list can still be scrolled.
    if (down.pointerType !== 'mouse' && !down.target.closest('.grip')) return;
    var ghost = null;
    var over = null;
    var box = chip.getBoundingClientRect();

    function move(e) {
      if (!ghost) {
        if (Math.hypot(e.clientX - down.clientX, e.clientY - down.clientY) < 6) return;
        ghost = chip.cloneNode(true);
        ghost.classList.add('ghost');
        ghost.style.width = box.width + 'px';
        document.body.appendChild(ghost);
        chip.classList.add('dragging');
      }
      e.preventDefault();
      ghost.style.left = (box.left + e.clientX - down.clientX) + 'px';
      ghost.style.top = (box.top + e.clientY - down.clientY) + 'px';
      var under = document.elementFromPoint(e.clientX, e.clientY);
      var zone = under && under.closest('.level');
      if (zone !== over) {
        if (over) over.classList.remove('over');
        over = zone;
        if (over) over.classList.add('over');
      }
      if (e.clientY < 70) window.scrollBy(0, -12);
      else if (e.clientY > window.innerHeight - 90) window.scrollBy(0, 12);
    }

    function end(e) {
      document.removeEventListener('pointermove', move);
      document.removeEventListener('pointerup', end);
      document.removeEventListener('pointercancel', end);
      if (!ghost) return;
      ghost.remove();
      chip.classList.remove('dragging');
      if (over) over.classList.remove('over');
      // A mouse drag ends in a click; don't let it follow the blog's link.
      var swallow = function (c) { c.preventDefault(); c.stopPropagation(); };
      document.addEventListener('click', swallow, true);
      setTimeout(function () { document.removeEventListener('click', swallow, true); }, 0);
      // Dropping an "auto" blog back where it was confirms that level.
      if (e.type === 'pointerup' && over &&
          (over !== chip.closest('.level') || chip.classList.contains('auto'))) {
        setLevel($('select', chip), over.dataset.level);
      }
    }

    document.addEventListener('pointermove', move, { passive: false });
    document.addEventListener('pointerup', end);
    document.addEventListener('pointercancel', end);
  }

  /* ---------- filters ---------- */

  function shapeBuilder(form) {
    var field = form.elements.field.value;
    var words = field === 'words';
    var input = form.elements.value;
    $('[data-lead]', form).textContent = ruleLead(field);
    form.elements.op.hidden = !words;
    $('[data-suffix]', form).hidden = !words;
    input.type = words ? 'number' : 'text';
    if (words) input.min = 1; else input.removeAttribute('min');
    input.placeholder = words ? '1000' : field === 'tags' ? 'a tag' : field === 'author' ? 'a name' : 'some words';
    if (field === 'tags') input.setAttribute('list', 'feed-tags'); else input.removeAttribute('list');
  }

  function addRule(form) {
    var field = form.elements.field.value;
    var words = field === 'words';
    post('/api/rules', {
      'feed-id': form.elements.scope.value === 'all' ? null : Number(form.dataset.feed),
      field: field,
      op: words ? form.elements.op.value : 'contains',
      value: words ? Number(form.elements.value.value) : form.elements.value.value.trim()
    }).then(refresh).catch(complain);
  }

  function editRule(trigger) {
    var host = trigger.closest('li');
    var open = $('.editor', host);
    $$('.editor').forEach(function (e) { e.remove(); });
    $$('button.reason').forEach(function (b) { b.setAttribute('aria-expanded', 'false'); });
    if (open) return;
    var data = trigger.dataset;
    var words = data.field === 'words';
    var op = el('select', { 'aria-label': 'Comparison' }, [
      el('option', { value: 'at-least' }, ['at least']),
      el('option', { value: 'at-most' }, ['at most'])
    ]);
    op.value = words ? data.op : 'at-least';
    var input = el('input', {
      type: words ? 'number' : 'text', min: words ? 1 : null, required: '', 'aria-label': 'Value'
    });
    input.value = data.value;
    var form = el('form', { 'class': 'editor' }, (words ? [op] : []).concat([
      input,
      el('button', { type: 'submit' }, ['Save']),
      button('Delete filter', function () {
        post('/api/rules/' + data.rule + '/delete').then(refresh).catch(complain);
      }, 'quiet')
    ]));
    form.addEventListener('submit', function (e) {
      e.preventDefault();
      post('/api/rules/' + data.rule, {
        op: words ? op.value : 'contains',
        value: words ? Number(input.value) : input.value.trim()
      }).then(refresh).catch(complain);
    });
    host.appendChild(form);
    trigger.setAttribute('aria-expanded', 'true');
    input.focus();
  }

  /* ---------- subscribing ---------- */

  function subscribe(input, control) {
    var label = control && control.textContent;
    if (control) { control.textContent = 'Subscribing…'; control.setAttribute('aria-busy', 'true'); }
    post('/api/subscribe', { input: input }).then(function (data) {
      location.href = '/feed/' + data.id + '?added=' + (data['new'] ? 1 : 0);
    }).catch(function (err) {
      if (control) { control.textContent = label; control.removeAttribute('aria-busy'); }
      complain(err);
    });
  }

  function unsubscribe(id) {
    post('/api/feed/' + id + '/unsubscribe').then(function () {
      $$('.banner').forEach(function (b) { b.remove(); });
      toast('Unsubscribed.', [['Undo', function () {
        post('/api/feed/' + id + '/resubscribe').then(function () {
          toast('You’re subscribed again.');
        }).catch(complain);
      }]], true);
    }).catch(complain);
  }

  function importOpml(input) {
    var file = input.files[0];
    var out = $('[data-import-result]');
    if (!file) return;
    out.textContent = 'Importing…';
    file.text().then(function (text) { return post('/api/import', text, true); }).then(function (r) {
      out.textContent = 'Added ' + r.added + (r.added === 1 ? ' blog.' : ' blogs.') +
        (r.failed ? ' ' + r.failed + ' couldn’t be added.' : '') +
        ' Their posts will arrive shortly.';
    }).catch(function (err) { out.textContent = err.message; });
  }

  /* ---------- typeahead ---------- */

  function searchOptions(q, data) {
    var options = [];
    if (looksLikeAddress(q)) {
      options.push({ title: 'Subscribe to ' + q, note: '', subscribe: q });
    }
    (data.feeds || []).forEach(function (f) {
      options.push({ title: f.title, note: f.domain || 'blog', href: '/feed/' + f.id });
    });
    (data.posts || []).slice(0, 8).forEach(function (p) {
      options.push({ title: p.title, note: p.feed, href: '/post/' + p.id });
    });
    (data.directory || []).slice(0, 5).forEach(function (d) {
      options.push({ title: d.title, note: 'Subscribe', subscribe: d.url });
    });
    return options;
  }

  function typeahead(form, n) {
    var input = $('input', form);
    var list = el('ul', { 'class': 'suggest', role: 'listbox', id: 'suggest-' + n, hidden: '' });
    var next = latest();
    var options = [];
    var active = -1;
    var timer;
    form.appendChild(list);
    input.setAttribute('role', 'combobox');
    input.setAttribute('aria-controls', list.id);
    input.setAttribute('aria-expanded', 'false');

    function show(open) {
      list.hidden = !open;
      input.setAttribute('aria-expanded', String(open));
    }
    function highlight(i) {
      active = i;
      $$('[role="option"]', list).forEach(function (li, j) {
        li.setAttribute('aria-selected', String(i === j));
        if (i === j) li.scrollIntoView({ block: 'nearest' });
      });
      if (i >= 0) input.setAttribute('aria-activedescendant', list.id + '-' + i);
      else input.removeAttribute('aria-activedescendant');
    }
    function choose(option) {
      if (option.href) location.href = option.href;
      else { show(false); subscribe(option.subscribe); toast('Subscribing…', [], true); }
    }
    function render() {
      list.replaceChildren.apply(list, options.map(function (o, i) {
        var li = el('li', { role: 'option', id: list.id + '-' + i },
          [el('span', {}, [o.title]), el('small', {}, [o.note || ''])]);
        li.addEventListener('pointerdown', function (e) { e.preventDefault(); });
        li.addEventListener('click', function () { choose(o); });
        return li;
      }));
      if (!options.length) list.appendChild(el('li', { 'class': 'none' }, ['Nothing yet. Try pasting an address.']));
      highlight(looksLikeAddress(input.value) && options.length ? 0 : -1);
      show(true);
    }
    function run() {
      var q = input.value.trim();
      var current = next();
      if (!q) { options = []; show(false); return; }
      fetch('/api/search?q=' + encodeURIComponent(q))
        .then(function (res) { return res.json(); })
        .then(function (data) {
          if (!current()) return;
          options = searchOptions(q, data);
          render();
        })
        .catch(function () { if (current()) show(false); });
    }

    input.addEventListener('input', function () {
      clearTimeout(timer);
      timer = setTimeout(run, 60);
    });
    input.addEventListener('focus', function () { if (input.value.trim()) run(); });
    input.addEventListener('blur', function () { next(); show(false); });
    input.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') {
        e.preventDefault();
        next();
        if (list.hidden) { input.value = ''; input.blur(); } else show(false);
      } else if ((e.key === 'ArrowDown' || e.key === 'ArrowUp') && !list.hidden && options.length) {
        e.preventDefault();
        var step = e.key === 'ArrowDown' ? 1 : -1;
        highlight(active < 0 && step < 0 ? options.length - 1 : (active + step + options.length) % options.length);
      } else if (e.key === 'Enter' && !list.hidden && options[active]) {
        e.preventDefault();
        choose(options[active]);
      }
    });
  }

  /* ---------- reader ---------- */

  function renderMath(node) {
    if (window.renderMathInElement) {
      window.renderMathInElement(node, {
        delimiters: [
          { left: '$$', right: '$$', display: true },
          { left: '\\(', right: '\\)', display: false },
          { left: '\\[', right: '\\]', display: true }
        ],
        throwOnError: false
      });
    }
  }

  function noteContent(id) {
    var target = document.getElementById(id);
    if (!target) return null;
    // A bare marker as target means the note is the block around it, unless the
    // server has already gathered the note up.
    if (target.textContent.trim().length < 6 && !target.hasAttribute('data-fn-note')) {
      target = target.closest('li, p, div, aside') || target;
    }
    var copy = target.cloneNode(true);
    // The server marks the links it knows lead back; the rest is a fallback.
    $$('a', copy).forEach(function (a) {
      var back = a.hasAttribute('data-fn-back') ||
        /backref|footnote-back|reversefootnote/i.test(a.className + ' ' + (a.getAttribute('rev') || ''));
      if (back || /^[\s\u21a9\u21b5\u2191\ufe0e^]+$/.test(a.textContent)) a.remove();
    });
    $$('[id]', copy).forEach(function (n) { n.removeAttribute('id'); });
    return Array.prototype.slice.call(copy.childNodes);
  }

  function footnotes(article) {
    var pop = null;
    var ref = null;
    var pinned = false;
    var timer;

    function close() {
      clearTimeout(timer);
      if (pop) pop.remove();
      if (ref) ref.removeAttribute('aria-expanded');
      pop = ref = null;
      pinned = false;
    }
    function later() {
      clearTimeout(timer);
      if (!pinned) timer = setTimeout(close, 250);
    }
    function open(a) {
      clearTimeout(timer);
      if (ref === a) return;
      close();
      var nodes = noteContent(a.dataset.fn);
      if (!nodes) return;
      ref = a;
      pop = el('div', { 'class': 'popover body', role: 'note', tabindex: '-1' }, nodes);
      a.setAttribute('aria-expanded', 'true');
      document.body.appendChild(pop);
      if (window.innerWidth < 600) {
        pop.classList.add('sheet');
      } else {
        var at = placePopover(a.getBoundingClientRect(),
          { width: pop.offsetWidth, height: pop.offsetHeight },
          { width: document.documentElement.clientWidth, height: window.innerHeight });
        pop.style.left = (at.left + window.scrollX) + 'px';
        pop.style.top = (at.top + window.scrollY) + 'px';
      }
      pop.addEventListener('pointerenter', function () { clearTimeout(timer); });
      pop.addEventListener('pointerleave', later);
    }

    $$('a.fn-ref', article).forEach(function (a) {
      a.addEventListener('pointerenter', function (e) {
        if (e.pointerType === 'mouse') { clearTimeout(timer); timer = setTimeout(function () { if (!pinned) open(a); }, 120); }
      });
      a.addEventListener('pointerleave', function (e) { if (e.pointerType === 'mouse') later(); });
      a.addEventListener('focus', function () { if (!pinned) open(a); });
      a.addEventListener('blur', later);
      a.addEventListener('click', function (e) {
        e.preventDefault();
        if (ref === a && pinned) { close(); return; }
        if (ref !== a) close();
        open(a);
        pinned = true;
      });
    });
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape' && pop) close();
    });
    document.addEventListener('pointerdown', function (e) {
      if (pop && !pop.contains(e.target) && !e.target.closest('.fn-ref')) close();
    });
  }

  function reader(article) {
    var id = article.dataset.reader;
    var body = $('.body', article);
    var url = '/api/post/' + id + '/progress';
    var armed = false;      // true once the post has really been looked at
    var touched = false;    // true once the reader scrolls by hand
    var saveTimer;
    var saved = '';

    function blocks() { return Array.prototype.slice.call(body.children); }

    function progress() {
      var r = body.getBoundingClientRect();
      return {
        fraction: readFraction(r.top, r.height, window.innerHeight),
        position: positionAt(blocks().map(function (b) { return b.getBoundingClientRect(); }), 0)
      };
    }

    function save(beacon) {
      if (!armed) return;
      var payload = JSON.stringify(progress());
      if (payload === saved) return;
      saved = payload;
      if (beacon && navigator.sendBeacon) {
        navigator.sendBeacon(url, new Blob([payload], { type: 'application/json' }));
      } else {
        fetch(url, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: payload, keepalive: true })
          .catch(function () { saved = ''; });
      }
    }

    function restore() {
      var p = parsePosition(article.dataset.position);
      var block = p && blocks()[p.block];
      if (!block || (p.block === 0 && p.offset === 0)) return;
      var r = block.getBoundingClientRect();
      window.scrollTo(0, window.scrollY + r.top + r.height * p.offset / 1000);
    }

    if ('scrollRestoration' in history) history.scrollRestoration = 'manual';
    renderMath(body);
    footnotes(article);
    restore();

    ['wheel', 'touchstart', 'keydown', 'pointerdown'].forEach(function (type) {
      window.addEventListener(type, function () { touched = true; }, { passive: true });
    });
    // Late images move the text; keep the place until the reader takes over.
    window.addEventListener('load', function () { if (!touched) restore(); });

    window.addEventListener('scroll', function () {
      if (touched) armed = true;
      clearTimeout(saveTimer);
      saveTimer = setTimeout(function () { save(false); }, 600);
    }, { passive: true });
    setTimeout(function () {
      if (document.visibilityState === 'visible') { armed = true; save(false); }
    }, 3000);
    window.addEventListener('pagehide', function () { save(true); });
    document.addEventListener('visibilitychange', function () {
      if (document.visibilityState === 'hidden') save(true);
    });

    var top = $('[data-from-top]', article);
    if (top) top.addEventListener('click', function (e) {
      e.preventDefault();
      touched = true;
      article.dataset.position = '';
      window.scrollTo(0, 0);
      top.parentNode.remove();
    });
  }

  /* ---------- keyboard ---------- */

  var goKey = false;

  function keys(e) {
    if (e.ctrlKey || e.metaKey || e.altKey || e.target.closest('input, select, textarea')) return;
    if (goKey) {
      goKey = false;
      var to = { m: '/', s: '/shelves', p: '/picks' }[e.key];
      if (to) { e.preventDefault(); location.href = to; return; }
    }
    if (e.key === 'g') {
      goKey = true;
      setTimeout(function () { goKey = false; }, 1000);
    } else if (e.key === '/') {
      e.preventDefault();
      $('.top .search input').focus();
    } else if (e.key === 'j' || e.key === 'k') {
      var links = $$('#main a.title, #main button.tile, #main h2 a, #main .results a, #main .chip .name')
        .filter(function (n) { return n.offsetParent !== null; });
      if (!links.length) return;
      var at = links.indexOf(document.activeElement);
      var to2 = e.key === 'j' ? Math.min(links.length - 1, at + 1) : Math.max(0, at - 1);
      e.preventDefault();
      links[to2].focus();
      links[to2].scrollIntoView({ block: 'nearest' });
    }
  }

  /* ---------- wiring: delegated, so swapped-in content just works ---------- */

  document.addEventListener('click', function (e) {
    var t;
    if ((t = e.target.closest('.face'))) rate(t);
    else if ((t = e.target.closest('.tile'))) toggleTile(t);
    else if ((t = e.target.closest('button.reason'))) editRule(t);
    else if ((t = e.target.closest('[data-tag]'))) {
      var form = t.closest('form');
      form.elements.field.value = 'tags';
      shapeBuilder(form);
      form.elements.value.value = t.dataset.tag;
      form.elements.value.focus();
    } else if ((t = e.target.closest('[data-unsubscribe]'))) unsubscribe(t.dataset.unsubscribe);
    else if ((t = e.target.closest('[data-subscribe]'))) {
      e.preventDefault();
      subscribe(t.dataset.subscribe, t);
    } else if ((t = e.target.closest('[data-bookmarklet]'))) {
      e.preventDefault();
      toast('Drag this to your bookmarks bar, then use it on a blog you like.');
    }
  });

  document.addEventListener('change', function (e) {
    var t = e.target;
    if (t.matches('.level-select')) setLevel(t, t.value);
    else if (t.name === 'field' && t.form.dataset.ruleForm !== undefined) {
      t.form.elements.value.value = '';
      shapeBuilder(t.form);
    } else if (t.matches('[data-setting]')) {
      var body = {};
      body[t.dataset.setting] = Number(t.value);
      post('/api/settings', body).then(function (saved) {
        t.value = saved[t.dataset.setting];
        toast('Saved.');
      }).catch(complain);
    } else if (t.matches('[data-import]')) importOpml(t);
  });

  document.addEventListener('submit', function (e) {
    var form = e.target;
    if (form.matches('[data-rule-form]')) {
      e.preventDefault();
      addRule(form);
    } else if (form.matches('[data-rename]')) {
      e.preventDefault();
      post('/api/feed/' + form.dataset.rename + '/rename', { title: form.elements.title.value })
        .then(refresh).catch(complain);
    }
  });

  document.addEventListener('pointerdown', startDrag);
  document.addEventListener('keydown', keys);
  $$('form[data-search]').forEach(typeahead);

  // The server guesses our address from headers; the browser knows it.
  $$('[data-bookmarklet]').forEach(function (a) {
    a.setAttribute('href', "javascript:location.href='" + location.origin + a.dataset.bookmarklet +
      "?url='+encodeURIComponent(location.href)");
  });

  var article = $('[data-reader]');
  if (article) reader(article);
})();
