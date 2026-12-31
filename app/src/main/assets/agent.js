// Page-side half of the agent's tools. Injected fresh for every call, so it survives navigation
// and keeps no state except the submit guard on window.__pbGuard.
// `pb` is used by the caller, see WebViewBrowser.callJs.
const pb = (() => {
  const ATTR = 'data-pb-index';
  const INTERACTIVE = [
    'a[href]', 'button', 'input:not([type=hidden])', 'select', 'textarea', 'summary',
    '[contenteditable=""]', '[contenteditable=true]', '[contenteditable=plaintext-only]',
    '[role=button]', '[role=link]', '[role=checkbox]', '[role=switch]', '[role=radio]',
    '[role=tab]', '[role=menuitem]', '[role=menuitemradio]', '[role=menuitemcheckbox]',
    '[role=option]', '[role=combobox]', '[role=textbox]', '[role=searchbox]',
    '[onclick]', '[data-action-id]',
  ].join(',');
  // Words that mean "this does something on my behalf". Over-asking is fine, under-asking is not.
  const RISKY = new RegExp('\\b(' + [
    'send', 'submit', 'post', 'publish', 'share', 'comment', 'reply', 'message', 'buy', 'purchase',
    'order', 'pay', 'checkout', 'check out', 'add to (cart|basket|bag)', 'bid', 'make offer',
    'send offer', 'is this (still )?available', 'donate', 'subscribe', 'unsubscribe', 'sign up',
    'register', 'create', 'confirm', 'accept', 'agree', 'allow', 'save', 'apply', 'update',
    'delete', 'remove', 'follow', 'unfollow', 'join', 'leave', 'invite', 'add friend', 'block',
    'report', 'log ?in', 'log ?out', 'sign ?in', 'sign ?out', 'book', 'reserve', 'rsvp', 'vote',
    'transfer', 'upload', 'call', 'turn (on|off)', 'enable', 'disable', 'deactivate',
  ].join('|') + ')\\b|^(un)?like$|^(un)?like (?!new\\b)', 'i');

  const clean = (s, max) => {
    s = (s || '').replace(/\s+/g, ' ').trim();
    return s.length > max ? s.slice(0, max - 1) + '…' : s;
  };

  // Every element under root in document order, going into open shadow roots.
  function* walk(root) {
    const tw = document.createTreeWalker(root, NodeFilter.SHOW_ELEMENT | NodeFilter.SHOW_TEXT);
    while (tw.nextNode()) {
      yield tw.currentNode;
      if (tw.currentNode.shadowRoot) yield* walk(tw.currentNode.shadowRoot);
    }
  }

  const isVisible = el => {
    if (el.checkVisibility) return el.checkVisibility({ visibilityProperty: true });
    return el.getClientRects().length > 0 && getComputedStyle(el).visibility === 'visible';
  };

  const parentOf = el => el.parentElement || (el.getRootNode() && el.getRootNode().host) || null;
  const isPointer = el => getComputedStyle(el).cursor === 'pointer';

  function closestAcross(el, selector) {
    for (let e = el; e; e = parentOf(e)) if (e.matches(selector)) return e;
    return null;
  }

  function labelParts(el) {
    const parts = [el.getAttribute('aria-label')];
    const by = el.getAttribute('aria-labelledby');
    if (by) parts.push(by.split(/\s+/).map(id => {
      const n = el.getRootNode().getElementById(id);
      return n ? n.textContent : '';
    }).join(' '));
    if (el.labels) for (const l of el.labels) parts.push(l.innerText);
    const isInput = el.tagName === 'INPUT';
    if (isInput && /^(submit|button|reset|image)$/.test(el.type)) parts.push(el.value || el.type);
    if (!isInput && !/^(TEXTAREA|SELECT)$/.test(el.tagName) && !el.isContentEditable) parts.push(el.innerText);
    parts.push(el.getAttribute('placeholder'), el.getAttribute('title'), el.getAttribute('alt'));
    const img = el.querySelector && el.querySelector('img[alt]:not([alt=""]),svg[aria-label]');
    if (img) parts.push(img.getAttribute('alt') || img.getAttribute('aria-label'));
    parts.push(el.getAttribute('name'));
    return parts.map(p => clean(p, 400)).filter(Boolean);
  }
  const labelOf = el => clean(labelParts(el)[0], 160);

  const TRACKING = /^(__cft__.*|__tn__|__xts__.*|tracking|ref|referral_.*|fbclid|gclid|utm_.*|browse_serp)$/;
  function hrefOf(a) {
    try {
      const u = new URL(a.href);
      if (!/^https?:$/.test(u.protocol)) return clean(a.href, 80);
      for (const k of [...u.searchParams.keys()]) if (TRACKING.test(k)) u.searchParams.delete(k);
      return clean(u.href, 300);
    } catch (e) { return ''; }
  }

  // Fields the agent must never fill in. Returns the reason, or null.
  function forbiddenField(el) {
    if (el.tagName !== 'INPUT' && el.tagName !== 'TEXTAREA') return null;
    const ac = (el.getAttribute('autocomplete') || '').toLowerCase();
    const hint = [el.name, el.id, el.placeholder, el.getAttribute('aria-label'),
      ...(el.labels ? [...el.labels].map(l => l.innerText) : [])].join(' ').toLowerCase();
    if (el.type === 'password' || /password|one-time-code/.test(ac) || /passw|passcode|one.time.code|\b2fa\b/.test(hint))
      return 'a password or login code field';
    if (/(^|\s)cc-/.test(ac) ||
        /card.?(number|num\b|no\b)|credit.?card|debit.?card|\bcvv2?\b|\bcvc2?\b|security.?code|\biban\b|routing.?number|account.?number|\bssn\b|social.?security/.test(hint))
      return 'a payment or financial details field';
    return null;
  }

  function kindOf(el) {
    const role = el.getAttribute('role');
    if (el.tagName === 'INPUT') {
      if (/^(submit|button|reset|image)$/.test(el.type)) return 'button';
      return 'input ' + el.type;
    }
    if (el.tagName === 'A' && el.hasAttribute('href') && (!role || role === 'link')) return 'link';
    if (el.tagName === 'SELECT') return 'select';
    if (el.tagName === 'TEXTAREA') return 'textarea';
    if (role) return role;
    if (el.isContentEditable) return 'textbox';
    if (el.tagName === 'BUTTON' || el.tagName === 'SUMMARY') return 'button';
    return 'clickable';
  }

  function describe(el) {
    let s = `${kindOf(el)} "${labelOf(el)}"`;
    if (el.tagName === 'A' && el.hasAttribute('href')) s += ` -> ${hrefOf(el)}`;
    if (el.tagName === 'SELECT') {
      const opts = [...el.options].slice(0, 20).map(o => clean(o.text, 30));
      s += ` selected="${clean((el.selectedOptions[0] || {}).text, 40)}" options=[${opts.join(' | ')}]`;
    } else if (forbiddenField(el)) {
      s += ' (off limits: only the user may fill this in)';
    } else if (/^(checkbox|radio)$/.test(el.type || '')) {
      s += el.checked ? ' checked' : ' unchecked';
    } else if (/^(INPUT|TEXTAREA)$/.test(el.tagName) && kindOf(el) !== 'button' && el.value) {
      s += ` value="${clean(el.value, 100)}"`;
    } else if (el.isContentEditable && el.innerText.trim()) {
      s += ` value="${clean(el.innerText, 100)}"`;
    }
    const checked = el.getAttribute('aria-checked') || el.getAttribute('aria-selected');
    if (checked) s += ` selected=${checked}`;
    if (el.disabled || el.getAttribute('aria-disabled') === 'true') s += ' disabled';
    return s;
  }

  function find(index) {
    for (const n of walk(document))
      if (n.nodeType === 1 && n.getAttribute(ATTR) === String(index)) return n;
    return null;
  }

  // Why a click needs the user's OK first, or null when it doesn't.
  function clickRisk(el) {
    const t = closestAcross(el, 'button,input,select,label,a[href],[role=button],[role=link],[role=switch],' +
      '[role=checkbox],[role=radio],[role=menuitem],[role=menuitemradio],[role=menuitemcheckbox],[data-action-id]') || el;
    const target = t.tagName === 'LABEL' && t.control ? t.control : t;
    if (/^(BUTTON|INPUT)$/.test(target.tagName)) {
      if (/^(submit|image)$/.test(target.type) && target.form) return 'submits a form';
      if (/^(checkbox|radio)$/.test(target.type)) return 'changes a setting or choice';
    }
    if (/^(switch|checkbox|radio|menuitemradio|menuitemcheckbox)$/.test(target.getAttribute('role') || ''))
      return 'changes a setting or choice';
    // A plain link with a long label is content (a listing, an article), not an action.
    const plainLink = target.tagName === 'A' && /^https?:/.test(target.href) &&
      !/^button$/.test(target.getAttribute('role') || '') && !/#$/.test(target.href);
    const nodes = new Set([el, t, target]);
    for (const n of nodes) for (const p of labelParts(n)) {
      if (plainLink && p.length > 30) continue;
      if (RISKY.test(p.slice(0, 60))) return 'looks like it sends, submits, buys or changes something';
    }
    return null;
  }

  // Safety net for submits the label check can't foresee: while an unapproved agent action is in
  // flight, form submissions are held back and reported so the app can ask first.
  function guard(approved) {
    const w = window;
    if (!w.__pbGuard) {
      const g = w.__pbGuard = { until: 0, blocked: null, tap: null };
      const block = form => {
        g.blocked = clean((form && (form.getAttribute('aria-label') || form.action)) || 'form', 200);
      };
      w.addEventListener('submit', e => {
        if (Date.now() < g.until) { e.preventDefault(); e.stopImmediatePropagation(); block(e.target); }
      }, true);
      // If the page shifts just before the agent's tap lands, don't let it press something else.
      for (const type of ['pointerdown', 'touchstart', 'mousedown', 'pointerup', 'touchend', 'mouseup', 'click']) {
        w.addEventListener(type, e => {
          if (!g.tap || Date.now() > g.tap.until || !e.isTrusted) return;
          if (e.composedPath().includes(g.tap.el)) { g.tap.hit = true; return; }
          if (g.tap.hit) return;
          e.stopImmediatePropagation();
          if (e.cancelable) e.preventDefault();
        }, { capture: true, passive: false });
      }
      const native = HTMLFormElement.prototype.submit;
      HTMLFormElement.prototype.submit = function () {
        if (Date.now() < g.until) block(this); else native.call(this);
      };
    }
    w.__pbGuard.blocked = null;
    w.__pbGuard.until = approved ? 0 : Date.now() + 5000;
  }

  // Where to tap to hit el, as fractions of the visible area, or null if something covers it.
  function tapSpot(el) {
    const vv = window.visualViewport;
    const area = vv ? { x: vv.offsetLeft, y: vv.offsetTop, w: vv.width, h: vv.height }
      : { x: 0, y: 0, w: innerWidth, h: innerHeight };
    // A link that wraps over lines can have a gap in its middle, so try its pieces too.
    for (const r of [el.getBoundingClientRect(), ...el.getClientRects()]) {
      const x = r.left + r.width / 2, y = r.top + r.height / 2;
      const fx = (x - area.x) / area.w, fy = (y - area.y) / area.h;
      if (!(fx > 0 && fx < 1 && fy > 0 && fy < 1)) continue;
      let hit = document.elementFromPoint(x, y);
      while (hit && hit.shadowRoot && hit.shadowRoot.elementFromPoint(x, y) &&
             hit.shadowRoot.elementFromPoint(x, y) !== hit) hit = hit.shadowRoot.elementFromPoint(x, y);
      for (let e = hit; e; e = parentOf(e)) if (e === el) return { x: fx, y: fy };
    }
    return null;
  }

  function scriptClick(el) {
    const r = el.getBoundingClientRect();
    const at = {
      bubbles: true, cancelable: true, composed: true, view: window, button: 0,
      clientX: r.left + r.width / 2, clientY: r.top + r.height / 2,
    };
    const ptr = { ...at, pointerId: 1, pointerType: 'touch', isPrimary: true };
    el.dispatchEvent(new PointerEvent('pointerdown', { ...ptr, buttons: 1 }));
    el.dispatchEvent(new MouseEvent('mousedown', { ...at, buttons: 1 }));
    if (el.focus) el.focus({ preventScroll: true });
    el.dispatchEvent(new PointerEvent('pointerup', ptr));
    el.dispatchEvent(new MouseEvent('mouseup', at));
    // A real click() runs default actions (links, checkboxes) but carries no coordinates.
    if (el.click) el.click(); else el.dispatchEvent(new MouseEvent('click', at));
  }

  const STALE = i => ({ error: `No element ${i} on the page now. Call read_page to get fresh numbers.` });

  return {
    readPage(limit) {
      if (!document.documentElement) return { error: 'The page has not started loading yet. Wait and try again.' };
      for (const n of walk(document)) if (n.nodeType === 1) n.removeAttribute(ATTR);
      const se = document.scrollingElement || document.documentElement;
      const above = Math.round(se.scrollTop);
      const below = Math.max(0, Math.round(se.scrollHeight - se.scrollTop - innerHeight));
      const head = `Title: ${clean(document.title, 200)}\nURL: ${clean(location.href, 600)}\n` +
        `Position: ${above}px of page above this point (not shown), ${below}px below the screen.\n`;
      const budget = limit - head.length - 400;

      // Text and elements both start at the top of the screen, so scrolling reveals more
      // of a long page instead of returning the same first chunk again.
      let text = '', textMore = false, lastBlock = null;
      const vis = new Map(), block = new Map();
      const visCached = el => { if (!vis.has(el)) vis.set(el, isVisible(el)); return vis.get(el); };
      const blockOf = el => {
        if (!block.has(el)) {
          let b = el;
          while (parentOf(b) && /^(inline|contents)$/.test(getComputedStyle(b).display)) b = parentOf(b);
          block.set(el, b);
        }
        return block.get(el);
      };
      const range = document.createRange();
      const els = [];
      for (const n of walk(document.body || document.documentElement)) {
        if (n.nodeType === 3) {
          if (textMore) continue;
          const t = n.data.replace(/\s+/g, ' ').trim(), p = n.parentElement || n.getRootNode().host;
          if (!t || !p || /^(SCRIPT|STYLE|NOSCRIPT|TEXTAREA|OPTION|TEMPLATE)$/.test(p.tagName) || !visCached(p)) continue;
          range.selectNodeContents(n);
          const r = range.getBoundingClientRect();
          if (r.bottom <= 0 || !r.width) continue;
          const b = blockOf(p);
          text += (text ? (b === lastBlock ? ' ' : '\n') : '') + t;
          lastBlock = b;
          if (text.length > budget) textMore = true;
        } else {
          const semantic = n.matches(INTERACTIVE);
          if (!semantic) {
            const p = parentOf(n);
            if (!p || !isPointer(n) || isPointer(p)) continue;
          }
          if (!visCached(n)) continue;
          const r = n.getBoundingClientRect();
          if (r.bottom <= 0 || r.width < 2 || r.height < 2) continue;
          els.push(n);
        }
      }
      const lines = [];
      let elsLen = 0;
      for (const el of els) {
        if (elsLen > budget) break;
        const d = describe(el);
        lines.push(d);
        elsLen += d.length + 8;
      }
      // Each half gets what it needs; if both are big, elements get the larger share.
      const elsBudget = Math.max(Math.floor(budget * 0.6), budget - text.length);
      let list = '', shown = 0;
      for (const d of lines) {
        const line = `[${shown + 1}] ${d}\n`;
        if (list.length + line.length > elsBudget) break;
        list += line;
        els[shown].setAttribute(ATTR, String(++shown));
      }
      const textBudget = budget - list.length;
      if (text.length > textBudget) { text = text.slice(0, textBudget); textMore = true; }
      let note = '';
      if (textMore || shown < els.length) {
        note = `\nTRUNCATED:${textMore ? ' the text was cut off.' : ''}` +
          `${shown < els.length ? ` Showing ${shown} of ${els.length} elements.` : ''}` +
          ' Scroll down and call read_page again for the rest.\n';
      }
      return { text: `${head}\n--- VISIBLE TEXT ---\n${text || '(none)'}\n\n--- ELEMENTS ---\n${list || '(none)\n'}${note}` };
    },

    click(index, approved) {
      const el = find(index);
      if (!el) return STALE(index);
      const what = describe(el);
      if (el.disabled || el.getAttribute('aria-disabled') === 'true') return { error: `Element ${index} is disabled: ${what}` };
      const risk = clickRisk(el);
      if (risk && !approved) return { confirm: risk, what };
      el.scrollIntoView({ block: 'center', inline: 'nearest', behavior: 'instant' });
      guard(approved);
      const text = `Clicked ${what}`;
      const spot = tapSpot(el);
      if (!spot) { scriptClick(el); return { text }; }
      // The app now taps there for real. Pages can tell a real tap from a scripted click, and
      // the browser only keeps proper history for real ones.
      window.__pbGuard.tap = { el, until: Date.now() + 1500, hit: false };
      return { text, tapX: spot.x, tapY: spot.y };
    },

    // Falls back to a scripted click when the tap from click() didn't arrive or would have hit
    // something else. After a navigation the guard is gone, and so is the reason to check.
    finishTap() {
      const tap = window.__pbGuard && window.__pbGuard.tap;
      if (!tap) return {};
      window.__pbGuard.tap = null;
      if (!tap.hit && tap.el.isConnected) scriptClick(tap.el);
      return {};
    },

    // A submission the guard held back since the last click, or null.
    takeBlocked() {
      const g = window.__pbGuard;
      if (!g) return {};
      const b = g.blocked;
      g.blocked = null;
      return b ? { confirm: 'submits a form', what: b } : {};
    },

    type(index, text) {
      let el = find(index);
      if (!el) return STALE(index);
      if (el.tagName === 'LABEL' && el.control) el = el.control;
      const what = describe(el);
      const bad = forbiddenField(el);
      if (bad) return { error: `Refused: element ${index} is ${bad}. Ask the user to fill it in themselves.` };
      if (el.disabled || el.readOnly) return { error: `Element ${index} can't be edited: ${what}` };
      el.scrollIntoView({ block: 'center', behavior: 'instant' });
      guard(false);
      if (el.tagName === 'SELECT') {
        const want = text.trim().toLowerCase();
        const o = [...el.options].find(o => o.text.trim().toLowerCase() === want || o.value.toLowerCase() === want);
        if (!o) return { error: `No option "${text}" in ${what}` };
        el.value = o.value;
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
        return { text: `Selected "${o.text.trim()}"` };
      }
      el.focus();
      if (el.isContentEditable) {
        const sel = getSelection(), range = document.createRange();
        range.selectNodeContents(el);
        sel.removeAllRanges();
        sel.addRange(range);
        document.execCommand('insertText', false, text);
      } else if (/^(INPUT|TEXTAREA)$/.test(el.tagName) && !/^(submit|button|reset|image|checkbox|radio|file|range|color)$/.test(el.type)) {
        // The native setter, so React and friends notice the change.
        const proto = el.tagName === 'INPUT' ? HTMLInputElement.prototype : HTMLTextAreaElement.prototype;
        Object.getOwnPropertyDescriptor(proto, 'value').set.call(el, text);
        el.dispatchEvent(new InputEvent('input', { bubbles: true, composed: true, data: text, inputType: 'insertText' }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      } else {
        return { error: `Element ${index} doesn't take text: ${what}` };
      }
      return { text: `Typed into ${what}` };
    },

    // Only called after the user has confirmed.
    pressEnter(index) {
      const el = find(index);
      if (!el) return STALE(index);
      guard(true);
      el.focus();
      const key = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true, cancelable: true, composed: true };
      const goOn = el.dispatchEvent(new KeyboardEvent('keydown', key)) &&
        el.dispatchEvent(new KeyboardEvent('keypress', key));
      el.dispatchEvent(new KeyboardEvent('keyup', key));
      if (goOn && el.tagName === 'INPUT' && el.form) el.form.requestSubmit();
      return { text: 'Pressed Enter' };
    },

    scroll(down, pages) {
      const dy = (down ? 1 : -1) * pages * innerHeight * 0.9;
      const canMove = e => down ? e.scrollTop + e.clientHeight < e.scrollHeight - 1 : e.scrollTop > 0;
      let target = document.scrollingElement || document.documentElement;
      if (!canMove(target)) {
        // The page itself can't move that way: use the scrollable box in the middle of the screen.
        for (let e = document.elementFromPoint(innerWidth / 2, innerHeight / 2); e; e = parentOf(e)) {
          if (/(auto|scroll)/.test(getComputedStyle(e).overflowY) && canMove(e)) { target = e; break; }
        }
      }
      const before = target.scrollTop;
      target.scrollBy({ top: dy, behavior: 'instant' });
      const moved = Math.round(target.scrollTop - before);
      const left = Math.max(0, Math.round(target.scrollHeight - target.scrollTop - target.clientHeight));
      return { text: moved ? `Scrolled ${moved}px. ${Math.round(target.scrollTop)}px above, ${left}px below.`
        : `Did not move: already at the ${down ? 'bottom' : 'top'}.` };
    },
  };
})();
