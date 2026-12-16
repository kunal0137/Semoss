/*******************************************************************************
 * Copyright 2015 Defense Health Agency (DHA)
 *
 * If your use of this software does not include any GPLv2 components:
 * 	Licensed under the Apache License, Version 2.0 (the "License");
 * 	you may not use this file except in compliance with the License.
 * 	You may obtain a copy of the License at
 *
 * 	  http://www.apache.org/licenses/LICENSE-2.0
 *
 * 	Unless required by applicable law or agreed to in writing, software
 * 	distributed under the License is distributed on an "AS IS" BASIS,
 * 	WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * 	See the License for the specific language governing permissions and
 * 	limitations under the License.
 * ----------------------------------------------------------------------------
 * If your use of this software includes any GPLv2 components:
 * 	This program is free software; you can redistribute it and/or
 * 	modify it under the terms of the GNU General Public License
 * 	as published by the Free Software Foundation; either version 2
 * 	of the License, or (at your option) any later version.
 *
 * 	This program is distributed in the hope that it will be useful,
 * 	but WITHOUT ANY WARRANTY; without even the implied warranty of
 * 	MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * 	GNU General Public License for more details.
 *******************************************************************************/
package prerna.remoteviewer.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.options.BoundingBox;
import com.microsoft.playwright.options.WaitUntilState;

import prerna.remoteviewer.security.RemoteBrowserUrlSafetyValidator;

/**
 * Single-call DOM snapshot, WeakMap node identity cache, semantic freshness
 * guards, and hit-tested action execution for fast browser MCP tools and the
 * Jev System-1 autopilot.
 *
 * <p>
 * Inspired by {@code jev-ultrafast}: one browser evaluation returns visible
 * text, indexed interactive controls, and freshness guards; model outputs never
 * become CSS selectors, coordinates, or executable JS. All Playwright calls
 * execute under {@link prerna.reactor.playwright.PlaywrightSession#getOperationLock()}.
 */
public final class RemoteBrowserFastSnapshot {

	private static final Logger classLogger = LogManager.getLogger(RemoteBrowserFastSnapshot.class);
	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	public static final int MAX_OBSERVED_ACTIONS = 250;
	public static final int DEFAULT_EXTRACT_MAX_CHARS = 12_000;

	/** Thrown when the live page mutated since a decision was produced. */
	public static class StalePageException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public StalePageException(String message) {
			super(message);
		}
	}

	/**
	 * Atomic DOM snapshot with code-owned WeakMap/Map node identity, lightweight
	 * shadow-DOM traversal, password-field detection (without leaking values),
	 * visible-only text extraction, and scoped freshness guards.
	 */
	static final String SNAPSHOT_JS = """
			() => {
			  if (!document.body) return null;
			  const cache = window.__semossBrowser ||= { ids: new WeakMap(), nodes: new Map(), next: 1 };
			  const identity = e => {
			    if (!cache.ids.has(e)) cache.ids.set(e, cache.next++);
			    const id = cache.ids.get(e);
			    cache.nodes.set(id, e);
			    return id;
			  };
			  for (const [id, e] of cache.nodes) if (!e.isConnected) cache.nodes.delete(id);
			  const isPassword = e => e.tagName === 'INPUT' && (e.type || '').toLowerCase() === 'password';
			  const safe = e => !['password', 'file', 'hidden'].includes((e.type || '').toLowerCase());
			  const isCheckable = e => e.tagName === 'INPUT' && ['checkbox', 'radio'].includes((e.type || '').toLowerCase());
			  const visible = (e, allowZeroOpacity = false) => {
			    if (!e || !e.isConnected || e.closest('[aria-hidden="true"],[inert]')) return false;
			    if (typeof e.checkVisibility === 'function') {
			      return e.checkVisibility({ checkOpacity: !allowZeroOpacity, checkVisibilityCSS: true });
			    }
			    const st = getComputedStyle(e);
			    return st.display !== 'none' && st.visibility !== 'hidden' && (allowZeroOpacity || parseFloat(st.opacity || '1') !== 0);
			  };
			  const controlBox = e => {
			    let r = e.getBoundingClientRect();
			    if (r.width > 1 && r.height > 1) return r;
			    if (isCheckable(e)) {
			      const lbl = (e.labels && e.labels[0]) || e.closest('label') || e.parentElement;
			      if (lbl && visible(lbl, false)) {
			        const lr = lbl.getBoundingClientRect();
			        if (lr.width > 1 && lr.height > 1) return lr;
			      }
			    }
			    return r;
			  };
			  const name = (e, seen = new Set()) => {
			    if (!e || seen.has(e)) return '';
			    seen.add(e);
			    const root = e.getRootNode ? e.getRootNode() : document;
			    const byId = id => (root && root.getElementById ? root.getElementById(id) : null) || document.getElementById(id);
			    const referenced = (e.getAttribute('aria-labelledby') || '').split(/\\s+/)
			      .map(id => name(byId(id), seen)).filter(Boolean).join(' ');
			    return (referenced || e.getAttribute('aria-label') ||
			      [...(e.labels || [])].map(l => name(l, seen)).filter(Boolean).join(' ') ||
			      (['button', 'submit', 'reset'].includes(e.type) ? e.value : '') || e.getAttribute('alt') ||
			      (e.tagName === 'INPUT' ? '' : [...e.childNodes].map(n => n.nodeType === 3 ? n.textContent :
			        n.nodeType === 1 && n.getAttribute('aria-hidden') !== 'true' ? name(n, seen) : '').join(' ').trim()) ||
			      e.getAttribute('title') || e.getAttribute('placeholder') || '').replace(/\\s+/g, ' ').trim().slice(0, 180);
			  };
			  const roles = ['button', 'link', 'checkbox', 'radio', 'switch', 'tab', 'menuitem', 'menuitemradio',
			    'menuitemcheckbox', 'option', 'gridcell', 'combobox', 'textbox', 'searchbox', 'spinbutton'];
			  const selector = 'a[href],button,input,textarea,select,summary,[contenteditable="true"],[tabindex="0"],' +
			    roles.map(r => '[role="' + r + '"]').join(',');
			  const cardSelector = 'li,[role="listitem"],[role="row"],article';
			  const role = e => {
			    const explicit = e.getAttribute('role');
			    if (roles.includes(explicit)) return explicit;
			    if (e.tagName === 'BUTTON' || e.tagName === 'SUMMARY') return 'button';
			    if (e.tagName === 'A') return 'link';
			    if (e.tagName === 'SELECT') return 'combobox';
			    if (e.tagName === 'TEXTAREA' || e.isContentEditable) return 'textbox';
			    if (e.tagName === 'INPUT') {
			      const t = (e.type || 'text').toLowerCase();
			      if (['checkbox', 'radio'].includes(t)) return t;
			      if (['button', 'submit', 'reset', 'image'].includes(t)) return 'button';
			      if (t === 'search') return 'searchbox';
			      if (t === 'number') return 'spinbutton';
			      if (['text', 'email', 'url', 'tel', 'date', 'datetime-local', 'time'].includes(t)) return 'textbox';
			    }
			    if (e.getAttribute('tabindex') === '0') return 'button';
			    if (e.tagName === 'LI' || explicit === 'listitem' || explicit === 'row' || e.tagName === 'ARTICLE') return 'listitem';
			    return null;
			  };
			  const collectRoots = () => {
			    const all = [document];
			    const maxRoots = 25;
			    for (let i = 0; i < all.length && all.length < maxRoots; i++) {
			      const els = all[i].querySelectorAll('*');
			      for (let j = 0; j < els.length && all.length < maxRoots; j++) {
			        if (els[j].shadowRoot) all.push(els[j].shadowRoot);
			      }
			    }
			    return all;
			  };
			  const roots = collectRoots();
			  let hasPasswordField = false;
			  for (const root of roots) {
			    for (const pw of root.querySelectorAll('input[type="password"]')) {
			      if (visible(pw)) { hasPasswordField = true; break; }
			    }
			    if (hasPasswordField) break;
			  }
			  cache.pageKey = () => [performance.timeOrigin, location.href, scrollX, scrollY, innerWidth, innerHeight,
			    [...document.querySelectorAll('input,textarea,select')].filter(safe)
			      .map(e => [identity(e), e.value, e.checked, e.selectedIndex, e.disabled, e.readOnly])];
			  cache.guard = e => {
			    if (!e?.isConnected || !visible(e, isCheckable(e))) return null;
			    return [identity(e), role(e), name(e),
			      e.readOnly ?? null, e.matches(':disabled'), e.getAttribute('aria-disabled'),
			      e.getAttribute('href')];
			  };
			  const openDialogs = [...document.querySelectorAll('dialog[open],[role="dialog"],[aria-modal="true"]')]
			    .filter(d => visible(d, false));
			  const topDialog = openDialogs.length ? openDialogs[openDialogs.length - 1] : null;
			  const actions = [];
			  const seenEl = new Set();
			  const pushAction = (e, rname, r, isCard) => {
			    const rawLabel = name(e) || (isCheckable(e) ? name(e.closest('label') || e.parentElement) : '') || rname;
			    if (isCard && (!rawLabel || rawLabel.length < 3)) return;
			    const base = {
			      node: identity(e),
			      role: rname,
			      label: rawLabel.slice(0, 180),
			      inDialog: Boolean(topDialog && topDialog.contains(e)),
			      rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) }
			    };
			    for (const key of ['checked', 'selected', 'expanded']) {
			      const val = e.getAttribute('aria-' + key);
			      if (val !== null) base[key] = val;
			    }
			    if (isCheckable(e)) base.checked = String(e.checked);
			    if (e.tagName === 'SELECT') {
			      const cur = [...e.selectedOptions].map(o => o.label).join(', ');
			      for (const o of e.options) {
			        if (!o.selected && !o.disabled && !o.closest('optgroup[disabled]')) {
			          actions.push({ ...base, kind: 'select', value: o.value, current_value: cur, label: base.label + ' -> ' + o.label });
			        }
			      }
			    } else {
			      const editable = !e.readOnly && e.getAttribute('aria-readonly') !== 'true' &&
			        (['textbox', 'searchbox', 'spinbutton'].includes(rname) ||
			          (rname === 'combobox' && ['INPUT', 'TEXTAREA'].includes(e.tagName)));
			      const value = 'value' in e ? String(e.value) :
			        (e.isContentEditable || rname === 'combobox' ? (e.innerText || '').trim() : '');
			      actions.push({ ...base, kind: editable ? 'fill' : 'click', value: value.slice(0, 500) });
			      if (editable) actions.push({ ...base, kind: 'click', value: value.slice(0, 500), label: 'Open ' + base.label });
			    }
			  };
			  for (const root of roots) {
			    for (const e of root.querySelectorAll(selector)) {
			      if (seenEl.has(e)) continue;
			      seenEl.add(e);
			      const checkable = isCheckable(e);
			      if (!safe(e) || !visible(e, checkable) || e.matches(':disabled') || e.closest('[aria-disabled="true"]')) continue;
			      const r = controlBox(e), x = r.x + r.width / 2, y = r.y + r.height / 2, rname = role(e);
			      if (!rname || r.width <= 0 || r.height <= 0 || x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) continue;
			      if (rname === 'gridcell' && e.querySelector('button,[role="button"]')) continue;
			      if (e.getAttribute('tabindex') === '0' && !roles.includes(e.getAttribute('role')) && !['A','BUTTON','INPUT','TEXTAREA','SELECT','SUMMARY'].includes(e.tagName)) {
			        const st = getComputedStyle(e);
			        if (st.cursor !== 'pointer' && !e.hasAttribute('jsaction') && !e.hasAttribute('onclick')) continue;
			        if (r.height > 320 || e.querySelector('input,textarea,select')) continue;
			      }
			      pushAction(e, rname, r, false);
			    }
			    for (const e of root.querySelectorAll(cardSelector)) {
			      if (seenEl.has(e)) continue;
			      seenEl.add(e);
			      if (!visible(e, false) || e.closest('[aria-disabled="true"]')) continue;
			      const r = e.getBoundingClientRect(), x = r.x + r.width / 2, y = r.y + r.height / 2;
			      if (r.width < 80 || r.height < 24 || r.height > 260 || x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) continue;
			      const st = getComputedStyle(e);
			      const clickableCard = st.cursor === 'pointer' || e.hasAttribute('onclick') || e.hasAttribute('jsaction');
			      if (!clickableCard) continue;
			      if (e.querySelector('input,textarea,select,a[href]')) continue;
			      pushAction(e, role(e) || 'listitem', r, true);
			    }
			  }
			  if (topDialog) {
			    actions.sort((a, b) => (b.inDialog ? 1 : 0) - (a.inDialog ? 1 : 0));
			  }
			  for (const a of actions) delete a.inDialog;
			  const words = [], walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);
			  const range = document.createRange();
			  let node, length = 0;
			  while ((node = walker.nextNode()) && length < 6000) {
			    const val = (node.textContent || '').trim(), parent = node.parentElement;
			    if (!val || !parent || parent.closest('script,style,noscript,template') || !visible(parent)) continue;
			    range.selectNodeContents(node);
			    const r = range.getBoundingClientRect();
			    if (r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < innerHeight && r.right > 0 && r.left < innerWidth) {
			      words.push(val);
			      length += val.length;
			    }
			  }
			  const text = words.join('\\n').slice(0, 6000);
			  const height = document.documentElement.scrollHeight;
			  const page_key = cache.pageKey(), guards = {};
			  for (const a of actions) if (!(a.node in guards)) guards[String(a.node)] = cache.guard(cache.nodes.get(a.node));
			  const semantics = actions.map(({ rect, ...action }) => action);
			  const marker = [performance.timeOrigin, location.href, scrollX, scrollY, innerWidth, innerHeight,
			    document.title, text, semantics, page_key[6]];
			  const omitted_actions = Math.max(0, actions.length - 250);
			  actions.splice(250);
			  actions.forEach((a, i) => { a.id = 'e' + (i + 1); });
			  if (scrollY + innerHeight < height - 2) actions.push({ id: 'scroll_down', kind: 'scroll', label: 'Scroll down', delta: 560 });
			  if (scrollY > 0) actions.push({ id: 'scroll_up', kind: 'scroll', label: 'Scroll up', delta: -560 });
			  actions.push({ id: 'wait', kind: 'wait', label: 'Wait for the page to update' });
			  return {
			    url: location.href,
			    title: document.title,
			    w: innerWidth,
			    h: innerHeight,
			    text,
			    hasPasswordField,
			    scroll: { y: scrollY, height },
			    actions,
			    marker,
			    page_key,
			    guards,
			    omitted_actions
			  };
			}
			""";

	static final String MARKER_JS = "() => { const state = (" + SNAPSHOT_JS + ")(); return state ? state.marker : null; }";

	static final String GUARD_CHECK_JS = """
			(nodeId) => {
			  const c = window.__semossBrowser;
			  return c ? [location.href, c.guard(c.nodes.get(nodeId))] : null;
			}
			""";

	/**
	 * Resolves live geometry and checks visibility, enabled state, and click
	 * occlusion by code-owned integer node ID. Never evaluates selectors.
	 */
	static final String ACT_RESOLVE_JS = """
			(action) => {
			  const e = window.__semossBrowser?.nodes.get(action.node);
			  if (!e?.isConnected || e.matches(':disabled') || e.closest('[aria-disabled="true"],[inert]')) return null;
			  const isCheckable = e.tagName === 'INPUT' && ['checkbox', 'radio'].includes((e.type || '').toLowerCase());
			  if (typeof e.checkVisibility === 'function' && !e.checkVisibility({ checkOpacity: !isCheckable, checkVisibilityCSS: true })) return null;
			  if (action.kind === 'fill' && (e.readOnly || e.getAttribute('aria-readonly') === 'true')) return null;
			  let r = e.getBoundingClientRect();
			  if (isCheckable && (r.width <= 1 || r.height <= 1)) {
			    const lbl = (e.labels && e.labels[0]) || e.closest('label') || e.parentElement;
			    if (lbl) r = lbl.getBoundingClientRect();
			  }
			  const x = r.x + r.width / 2, y = r.y + r.height / 2;
			  if (!r.width || !r.height || x < 0 || y < 0 || x >= innerWidth || y >= innerHeight) return null;
			  const root = e.getRootNode ? e.getRootNode() : document;
			  const topEl = (root && typeof root.elementFromPoint === 'function')
			    ? root.elementFromPoint(x, y)
			    : document.elementFromPoint(x, y);
			  if (topEl && !e.contains(topEl) && topEl !== e) {
			    // Allow labels, Material checkbox wrappers, or shadow host wrapping the element
			    const docTop = document.elementFromPoint(x, y);
			    const parentMatch = isCheckable && e.parentElement && (e.parentElement.contains(docTop) || docTop?.contains(e));
			    if (docTop && !e.contains(docTop) && docTop !== e && !parentMatch && (!e.labels || ![...e.labels].some(l => l.contains(docTop)))) {
			      return null;
			    }
			  }
			  if (action.kind === 'select') {
			    if (e.tagName !== 'SELECT' || ![...e.options].some(o => o.value === action.value &&
			        !o.disabled && !o.closest('optgroup[disabled]'))) return null;
			    e.value = action.value;
			    e.dispatchEvent(new Event('input', { bubbles: true }));
			    e.dispatchEvent(new Event('change', { bubbles: true }));
			  }
			  return { x, y, rect: { x: Math.round(r.x), y: Math.round(r.y), w: Math.round(r.width), h: Math.round(r.height) } };
			}
			""";

	/** Event-driven post-action settle (<=2 rAF / 50ms, or <=200ms for combobox options). */
	static final String SETTLE_JS = """
			(action) => new Promise(resolve => {
			  const field = action && typeof action.node === 'number' ? window.__semossBrowser?.nodes.get(action.node) : null;
			  const autocomplete = action && action.kind === 'fill' && field?.getAttribute('role') === 'combobox';
			  let frames = 0, stopped = false;
			  const finish = () => { if (!stopped) { stopped = true; resolve(true); } };
			  setTimeout(finish, autocomplete ? 200 : 50);
			  const ready = () => {
			    if (stopped) return;
			    if (++frames >= 2) {
			      if (!autocomplete) { finish(); return; }
			      const ids = (field?.getAttribute('aria-controls') || field?.getAttribute('aria-owns') || '')
			        .split(/\\s+/).filter(Boolean);
			      const roots = ids.length ? ids.map(id => document.getElementById(id)).filter(Boolean) : [document];
			      const options = roots.flatMap(root => [...root.querySelectorAll('[role="option"]')]);
			      if (options.some(el => {
			        const r = el.getBoundingClientRect();
			        return r.width > 0 && r.height > 0 && r.bottom > 0 && r.top < innerHeight;
			      })) { finish(); return; }
			    }
			    requestAnimationFrame(ready);
			  };
			  requestAnimationFrame(ready);
			})
			""";

	static final String EXTRACT_JS = """
			(opts) => {
			  const mode = (opts?.mode || 'all').toLowerCase();
			  const maxChars = Math.max(500, Math.min(50000, Number(opts?.maxChars || 12000)));
			  const visible = e => {
			    if (!e || !e.isConnected || e.closest('script,style,noscript,template,[aria-hidden="true"],[inert]')) return false;
			    if (typeof e.checkVisibility === 'function') return e.checkVisibility({ checkOpacity: true, checkVisibilityCSS: true });
			    const st = getComputedStyle(e);
			    return st.display !== 'none' && st.visibility !== 'hidden';
			  };
			  const out = { url: location.href, title: document.title };
			  if (mode === 'all' || mode === 'text') {
			    const chunks = [];
			    let len = 0;
			    const walker = document.createTreeWalker(document.body || document.documentElement, NodeFilter.SHOW_TEXT);
			    let n;
			    while ((n = walker.nextNode()) && len < maxChars) {
			      const t = (n.textContent || '').replace(/\\s+/g, ' ').trim();
			      if (!t || !n.parentElement || !visible(n.parentElement)) continue;
			      chunks.push(t);
			      len += t.length + 1;
			    }
			    out.text = chunks.join('\\n').slice(0, maxChars);
			  }
			  if (mode === 'all' || mode === 'headings') {
			    out.headings = [...document.querySelectorAll('h1,h2,h3,h4')]
			      .filter(visible)
			      .map(h => ({ level: h.tagName.toLowerCase(), text: (h.innerText || '').replace(/\\s+/g, ' ').trim().slice(0, 200) }))
			      .filter(h => h.text)
			      .slice(0, 40);
			  }
			  if (mode === 'all' || mode === 'links') {
			    out.links = [...document.querySelectorAll('a[href]')]
			      .filter(visible)
			      .map(a => ({ text: (a.innerText || a.getAttribute('aria-label') || '').replace(/\\s+/g, ' ').trim().slice(0, 140), href: a.href }))
			      .filter(l => l.href && (l.href.startsWith('http://') || l.href.startsWith('https://')))
			      .slice(0, 60);
			  }
			  if (mode === 'all' || mode === 'tables') {
			    out.tables = [...document.querySelectorAll('table')].filter(visible).slice(0, 5).map(tbl => {
			      const rows = [...tbl.querySelectorAll('tr')].slice(0, 30).map(tr =>
			        [...tr.querySelectorAll('th,td')].slice(0, 15).map(c => (c.innerText || '').replace(/\\s+/g, ' ').trim().slice(0, 120))
			      );
			      return { rows };
			    });
			  }
			  return out;
			}
			""";

	private RemoteBrowserFastSnapshot() {
	}

	/**
	 * Captures a single-call atomic DOM snapshot under {@code operationLock},
	 * retrying briefly if the document is mid-navigation.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> observe(RemoteBrowserSession session) {
		if (session == null || session.isClosed()) {
			throw new IllegalStateException("Browser session is closed or unavailable");
		}
		for (int attempt = 0; attempt < 10; attempt++) {
			session.getPlaywrightSession().getOperationLock().lock();
			try {
				Page page = session.getActivePage();
				if (page == null || page.isClosed()) {
					throw new IllegalStateException("No active browser page");
				}
				Object raw = page.evaluate(SNAPSHOT_JS);
				if (raw instanceof Map<?, ?> rawMap) {
					Map<String, Object> info = new LinkedHashMap<>((Map<String, Object>) rawMap);
					if (attempt < 3 && isTransientEmptySpaSnapshot(info)) {
						// Heavy SPAs (e.g. Google Travel) can briefly report "Page loaded." with 0 DOM controls
						// right after navigation/modal transitions; pause briefly for client hydration.
						sleepQuietly(200);
						continue;
					}
					info.put("fingerprint", fingerprint(info));
					info.put("sessionId", session.getSessionId());
					info.put("activeTabId", session.getActiveTabId());
					info.put("tabs", collectTabs(session));
					info.put("controlState", session.getControlStateMap());
					session.setLastFastSnapshot(info);
					session.touchActivity();
					return info;
				}
			} catch (RuntimeException e) {
				if (attempt == 9) {
					throw new StalePageException("Document did not settle for snapshot: " + e.getMessage());
				}
			} finally {
				session.getPlaywrightSession().getOperationLock().unlock();
			}
			sleepQuietly(30);
		}
		throw new StalePageException("Page did not settle");
	}

	/**
	 * Checks whether {@code snapshot} is still semantically fresh before mutating.
	 */
	@SuppressWarnings("unchecked")
	public static boolean fresh(RemoteBrowserSession session, Map<String, Object> snapshot, Map<String, Object> action) {
		if (session == null || snapshot == null) {
			return false;
		}
		session.getPlaywrightSession().getOperationLock().lock();
		try {
			Page page = session.getActivePage();
			if (page == null || page.isClosed()) {
				return false;
			}
			if (action != null) {
				String kind = String.valueOf(action.getOrDefault("kind", ""));
				if ("click".equals(kind) || "fill".equals(kind) || "select".equals(kind)) {
					Object nodeObj = action.get("node");
					if (!(nodeObj instanceof Number num)) {
						return false;
					}
					int nodeId = num.intValue();
					Object current = page.evaluate(GUARD_CHECK_JS, nodeId);
					Object guardsObj = snapshot.get("guards");
					Object expectedGuard = guardsObj instanceof Map<?, ?> guards ? guards.get(String.valueOf(nodeId)) : null;
					if (expectedGuard == null) {
						return false;
					}
					List<Object> expected = new ArrayList<>(2);
					expected.add(snapshot.get("url"));
					expected.add(expectedGuard);
					return GSON.toJson(current).equals(GSON.toJson(expected));
				}
				if ("scroll".equals(kind)) {
					return true;
				}
			}
			Object currentMarker = page.evaluate(MARKER_JS);
			return GSON.toJson(currentMarker).equals(GSON.toJson(snapshot.get("marker")));
		} catch (RuntimeException e) {
			return false;
		} finally {
			session.getPlaywrightSession().getOperationLock().unlock();
		}
	}

	/**
	 * Executes one validated action from {@code snapshot} under
	 * {@code operationLock}, checking freshness and live geometry/hit-testing first.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> act(RemoteBrowserSession session, Map<String, Object> action,
			Map<String, Object> snapshot, String text) {
		if (session == null || session.isClosed()) {
			throw new IllegalStateException("Browser session is closed or unavailable");
		}
		if (action == null) {
			throw new IllegalArgumentException("Action is required");
		}
		String kind = String.valueOf(action.getOrDefault("kind", "")).toLowerCase();

		// Navigation & tab controls don't depend on a DOM node guard.
		if ("navigate".equals(kind)) {
			String url = normalizeUrl(String.valueOf(action.getOrDefault("url", "")));
			RemoteBrowserUrlSafetyValidator.validate(url);
			session.getPlaywrightSession().getOperationLock().lock();
			try {
				Page page = session.getActivePage();
				if (page == null || page.isClosed()) {
					throw new IllegalStateException("No active browser page");
				}
				page.navigate(url, new Page.NavigateOptions().setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
				session.markFrameDirty();
				session.touchActivity();
				return Map.of("executed", "navigate", "url", page.url());
			} finally {
				session.getPlaywrightSession().getOperationLock().unlock();
			}
		}
		if ("back".equals(kind) || "forward".equals(kind) || "reload".equals(kind)) {
			session.getPlaywrightSession().getOperationLock().lock();
			try {
				Page page = session.getActivePage();
				if (page == null || page.isClosed()) {
					throw new IllegalStateException("No active browser page");
				}
				if ("back".equals(kind)) {
					page.goBack();
				} else if ("forward".equals(kind)) {
					page.goForward();
				} else {
					page.reload();
				}
				session.markFrameDirty();
				session.touchActivity();
				return Map.of("executed", kind, "url", page.url());
			} finally {
				session.getPlaywrightSession().getOperationLock().unlock();
			}
		}
		if ("switch_tab".equals(kind)) {
			String tabId = String.valueOf(action.getOrDefault("tabId", ""));
			if (!session.setActiveTabId(tabId)) {
				throw new IllegalArgumentException("Tab '" + tabId + "' not found or closed");
			}
			session.markFrameDirty();
			RemoteBrowserSessionManager.getInstance().sendTabState(session);
			return Map.of("executed", "switch_tab", "activeTabId", session.getActiveTabId());
		}
		if ("key".equals(kind)) {
			String key = String.valueOf(action.getOrDefault("key", "")).trim();
			if (key.isEmpty() || key.length() > 64) {
				throw new IllegalArgumentException("Invalid key value");
			}
			session.getPlaywrightSession().getOperationLock().lock();
			try {
				Page page = session.getActivePage();
				if (page == null || page.isClosed()) {
					throw new IllegalStateException("No active browser page");
				}
				page.keyboard().press(key);
				settleQuietly(page, action);
				session.markFrameDirty();
				session.touchActivity();
				return Map.of("executed", "key", "key", key);
			} finally {
				session.getPlaywrightSession().getOperationLock().unlock();
			}
		}
		if ("wait".equals(kind)) {
			long ms = 150L;
			if (action.get("ms") instanceof Number num) {
				ms = Math.max(50L, Math.min(5_000L, num.longValue()));
			}
			sleepQuietly(ms);
			session.touchActivity();
			return Map.of("executed", String.valueOf(action.getOrDefault("id", "wait")), "waitedMs", ms);
		}

		// DOM-coupled actions require snapshot freshness verification
		if (snapshot != null && !fresh(session, snapshot, action)) {
			throw new StalePageException("Page changed since this decision. Observe again.");
		}

		session.getPlaywrightSession().getOperationLock().lock();
		try {
			Page page = session.getActivePage();
			if (page == null || page.isClosed()) {
				throw new IllegalStateException("No active browser page");
			}
			if ("scroll".equals(kind)) {
				double delta = action.get("delta") instanceof Number num ? num.doubleValue() : 560.0;
				page.mouse().move(Math.min(550.0, session.getViewportWidth() / 2.0),
						Math.min(400.0, session.getViewportHeight() / 2.0));
				page.mouse().wheel(0, delta);
				settleQuietly(page, action);
				session.markFrameDirty();
				session.touchActivity();
				return Map.of("executed", String.valueOf(action.getOrDefault("id", "scroll")), "delta", delta);
			}

			if (!(action.get("node") instanceof Number)) {
				throw new IllegalArgumentException("Invalid observed node reference");
			}
			Object resolvedObj = page.evaluate(ACT_RESOLVE_JS, action);
			if (!(resolvedObj instanceof Map<?, ?> resolved)) {
				if ("select".equals(kind)) {
					throw new IllegalStateException("Dropdown execution was not confirmed; inspect before retrying.");
				}
				throw new StalePageException("Target changed, is disabled, or is covered. Observe again.");
			}
			double x = ((Number) resolved.get("x")).doubleValue();
			double y = ((Number) resolved.get("y")).doubleValue();
			if (!"select".equals(kind)) {
				page.mouse().click(x, y);
				if ("fill".equals(kind)) {
					if (text == null) {
						throw new IllegalArgumentException("Text value is required for fill action");
					}
					page.keyboard().press("Control+A");
					page.keyboard().press("Meta+A");
					page.keyboard().press("Backspace");
					page.keyboard().insertText(text);
				}
			}
			settleQuietly(page, action);
			session.markFrameDirty();
			session.touchActivity();
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("executed", String.valueOf(action.getOrDefault("id", kind)));
			out.put("kind", kind);
			out.put("label", action.getOrDefault("label", ""));
			out.put("rect", resolved.get("rect"));
			return out;
		} finally {
			session.getPlaywrightSession().getOperationLock().unlock();
		}
	}

	/**
	 * Extracts structured visible text, headings, links, and/or tables in a single
	 * evaluation under {@code operationLock}.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> extract(RemoteBrowserSession session, String mode, int maxChars) {
		if (session == null || session.isClosed()) {
			throw new IllegalStateException("Browser session is closed or unavailable");
		}
		int boundedMax = maxChars > 0 ? Math.min(maxChars, 50_000) : DEFAULT_EXTRACT_MAX_CHARS;
		String resolvedMode = (mode == null || mode.isBlank()) ? "all" : mode.trim().toLowerCase();
		session.getPlaywrightSession().getOperationLock().lock();
		try {
			Page page = session.getActivePage();
			if (page == null || page.isClosed()) {
				throw new IllegalStateException("No active browser page");
			}
			Object raw = page.evaluate(EXTRACT_JS, Map.of("mode", resolvedMode, "maxChars", boundedMax));
			session.touchActivity();
			if (raw instanceof Map<?, ?> rawMap) {
				Map<String, Object> out = new LinkedHashMap<>((Map<String, Object>) rawMap);
				out.put("sessionId", session.getSessionId());
				out.put("activeTabId", session.getActiveTabId());
				return out;
			}
			return Map.of("sessionId", session.getSessionId(), "url", page.url(), "title", page.title(), "text", "");
		} finally {
			session.getPlaywrightSession().getOperationLock().unlock();
		}
	}

	/**
	 * Captures Playwright's native full accessibility tree ({@code ariaSnapshot})
	 * under {@code operationLock} so the main LLM can inspect custom widgets
	 * (hidden Material checkboxes, clickable list cards, complex modals) that the
	 * simplified DOM snapshot may omit.
	 */
	public static String captureAriaSnapshot(RemoteBrowserSession session, int maxChars) {
		if (session == null || session.isClosed()) {
			return "";
		}
		int cap = maxChars > 0 ? Math.min(maxChars, 40_000) : 16_000;
		session.getPlaywrightSession().getOperationLock().lock();
		try {
			Page page = session.getActivePage();
			if (page == null || page.isClosed()) {
				return "";
			}
			String aria = page.locator("body").ariaSnapshot(new Locator.AriaSnapshotOptions().setTimeout(4_000));
			if (aria == null) {
				return "";
			}
			if (aria.length() > cap) {
				return aria.substring(0, cap) + "\n... [truncated]";
			}
			return aria;
		} catch (Exception e) {
			classLogger.debug("ariaSnapshot capture failed: {}", e.getMessage());
			return "";
		} finally {
			session.getPlaywrightSession().getOperationLock().unlock();
		}
	}

	/**
	 * Executes a direct Playwright locator or coordinate action under
	 * {@code operationLock} for main-LLM fallback when the simplified DOM snapshot
	 * cannot target a custom widget.
	 */
	public static Map<String, Object> actWithPlaywright(RemoteBrowserSession session, String operation,
			String selector, Double x, Double y, String text, String key) {
		if (session == null || session.isClosed()) {
			throw new IllegalStateException("Browser session is closed or unavailable");
		}
		String op = operation == null ? "" : operation.trim().toLowerCase();
		boolean hasSelector = selector != null && !selector.isBlank();
		boolean hasCoords = x != null && y != null && Double.isFinite(x) && Double.isFinite(y);
		if (!hasSelector && !hasCoords) {
			throw new IllegalArgumentException("Either 'selector' or ('x', 'y') is required for Playwright fallback action");
		}

		session.getPlaywrightSession().getOperationLock().lock();
		try {
			Page page = session.getActivePage();
			if (page == null || page.isClosed()) {
				throw new IllegalStateException("No active browser page");
			}
			Map<String, Object> out = new LinkedHashMap<>();
			out.put("mode", "playwright_fallback");
			out.put("kind", op);

			if (hasSelector) {
				Locator loc = page.locator(selector.trim()).first();
				loc.waitFor(new Locator.WaitForOptions().setTimeout(2_000));
				BoundingBox box = null;
				try {
					box = loc.boundingBox();
				} catch (Exception ignored) {
				}
				switch (op) {
				case "click" -> loc.click(new Locator.ClickOptions().setTimeout(2_500));
				case "dblclick", "double_click" -> loc.dblclick(new Locator.DblclickOptions().setTimeout(2_500));
				case "hover" -> loc.hover(new Locator.HoverOptions().setTimeout(2_500));
				case "check" -> loc.check(new Locator.CheckOptions().setTimeout(2_500));
				case "uncheck" -> loc.uncheck(new Locator.UncheckOptions().setTimeout(2_500));
				case "type", "fill", "type_text" -> {
					if (text == null) {
						throw new IllegalArgumentException("Text value is required for " + op);
					}
					loc.fill(text, new Locator.FillOptions().setTimeout(2_500));
				}
				case "select" -> {
					if (text == null || text.isBlank()) {
						throw new IllegalArgumentException("Option value/label in 'text' is required for select");
					}
					loc.selectOption(text, new Locator.SelectOptionOptions().setTimeout(2_500));
				}
				case "key", "press_key" -> {
					if (key == null || key.isBlank()) {
						throw new IllegalArgumentException("Key name is required for " + op);
					}
					loc.press(key.trim(), new Locator.PressOptions().setTimeout(2_500));
				}
				default -> throw new IllegalArgumentException("Unsupported Playwright selector operation: " + op);
				}
				out.put("selector", selector.trim());
				out.put("label", selector.trim());
				if (box != null) {
					out.put("rect", Map.of("x", Math.round(box.x), "y", Math.round(box.y), "w", Math.round(box.width),
							"h", Math.round(box.height)));
				}
			} else {
				double cx = Math.max(0.0, Math.min(session.getViewportWidth() - 1.0, x));
				double cy = Math.max(0.0, Math.min(session.getViewportHeight() - 1.0, y));
				switch (op) {
				case "click" -> page.mouse().click(cx, cy);
				case "dblclick", "double_click" -> page.mouse().dblclick(cx, cy);
				case "hover" -> page.mouse().move(cx, cy);
				case "type", "fill", "type_text" -> {
					if (text == null) {
						throw new IllegalArgumentException("Text value is required for " + op);
					}
					page.mouse().click(cx, cy);
					page.keyboard().press("Control+A");
					page.keyboard().press("Meta+A");
					page.keyboard().press("Backspace");
					page.keyboard().insertText(text);
				}
				default -> throw new IllegalArgumentException("Unsupported coordinate operation: " + op);
				}
				out.put("x", Math.round(cx));
				out.put("y", Math.round(cy));
				out.put("label", "(" + Math.round(cx) + ", " + Math.round(cy) + ")");
				out.put("rect", Map.of("x", Math.round(cx) - 8, "y", Math.round(cy) - 8, "w", 16, "h", 16));
			}

			settleQuietly(page, Map.of("kind", op));
			session.markFrameDirty();
			session.touchActivity();
			return out;
		} finally {
			session.getPlaywrightSession().getOperationLock().unlock();
		}
	}

	/**
	 * Builds the dynamic indexed element table + per-operation target maps matching
	 * {@code jev-ultrafast/model.py#action_space}.
	 */
	@SuppressWarnings("unchecked")
	public static ActionSpace buildActionSpace(List<Map<String, Object>> actions) {
		List<Map<String, Object>> elements = new ArrayList<>();
		Map<Object, String> nodeToIndex = new LinkedHashMap<>();
		Map<String, Map<String, Map<String, Object>>> targets = new LinkedHashMap<>();
		Map<String, Map<String, Object>> controls = new LinkedHashMap<>();

		Map<String, String> kindToOp = Map.of("click", "CLICK", "fill", "TYPE_TEXT", "select", "SELECT");
		if (actions != null) {
			for (Map<String, Object> action : actions) {
				String kind = String.valueOf(action.getOrDefault("kind", ""));
				String op = kindToOp.get(kind);
				if (op == null) {
					String controlId = String.valueOf(action.getOrDefault("id", "")).toUpperCase();
					if (!controlId.isBlank()) {
						controls.put(controlId, action);
					}
					continue;
				}
				Object node = action.get("node");
				String index = nodeToIndex.get(node);
				if (index == null) {
					index = String.valueOf(elements.size() + 1);
					nodeToIndex.put(node, index);
					Map<String, Object> element = new LinkedHashMap<>();
					element.put("index", index);
					String rawLabel = String.valueOf(action.getOrDefault("label", ""));
					element.put("label", rawLabel.split(" -> ", 2)[0]);
					for (String k : List.of("role", "value", "checked", "selected", "expanded")) {
						if (action.containsKey(k)) {
							element.put(k, action.get(k));
						}
					}
					element.put("operations", new ArrayList<String>());
					if ("select".equals(kind)) {
						element.put("value", action.getOrDefault("current_value", ""));
						element.put("options", new ArrayList<Map<String, Object>>());
					}
					elements.add(element);
				}
				Map<String, Object> element = elements.get(Integer.parseInt(index) - 1);
				List<String> ops = (List<String>) element.get("operations");
				if (!ops.contains(op)) {
					ops.add(op);
				}
				String targetKey = index;
				if ("select".equals(kind)) {
					List<Map<String, Object>> opts = (List<Map<String, Object>>) element.computeIfAbsent("options",
							k -> new ArrayList<Map<String, Object>>());
					targetKey = index + ":" + (opts.size() + 1);
					Map<String, Object> opt = new LinkedHashMap<>();
					opt.put("index", targetKey);
					opt.put("label", action.getOrDefault("label", ""));
					opt.put("value", action.getOrDefault("value", ""));
					opts.add(opt);
				}
				targets.computeIfAbsent(op, k -> new LinkedHashMap<>()).put(targetKey, action);
			}
		}
		return new ActionSpace(elements, targets, controls);
	}

	/**
	 * Resolves a human/LLM element reference (e.g. {@code "3"}, {@code "[3]"},
	 * {@code "3:2"}, or {@code "e5"}) for a given operation against a snapshot.
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> resolveActionByRef(Map<String, Object> snapshot, String operation, String ref) {
		if (snapshot == null) {
			return null;
		}
		List<Map<String, Object>> actions = (List<Map<String, Object>>) snapshot.get("actions");
		if (actions == null || actions.isEmpty()) {
			return null;
		}
		String cleanRef = ref == null ? "" : ref.trim().replaceAll("^\\[|\\]$", "");
		String normalizedOp = operation == null ? "" : operation.trim().toUpperCase();
		if ("FILL".equals(normalizedOp) || "TYPE".equals(normalizedOp)) {
			normalizedOp = "TYPE_TEXT";
		}
		ActionSpace space = buildActionSpace(actions);
		if (!normalizedOp.isEmpty() && space.targets().containsKey(normalizedOp)) {
			Map<String, Object> direct = space.targets().get(normalizedOp).get(cleanRef);
			if (direct != null) {
				return direct;
			}
		}
		// Match by action id (e.g. "e5", "scroll_down", "scroll_up", "wait")
		for (Map<String, Object> a : actions) {
			if (cleanRef.equalsIgnoreCase(String.valueOf(a.get("id")))) {
				return a;
			}
		}
		// Fallback: match by element index across any compatible op
		for (Map<String, Map<String, Object>> group : space.targets().values()) {
			if (group.containsKey(cleanRef)) {
				return group.get(cleanRef);
			}
		}
		return null;
	}

	/**
	 * Produces a compact, token-efficient snapshot payload for MCP tool results
	 * (omitting heavy internal guards/markers).
	 */
	@SuppressWarnings("unchecked")
	public static Map<String, Object> formatCompactSnapshot(Map<String, Object> snapshot) {
		List<Map<String, Object>> actions = (List<Map<String, Object>>) snapshot.get("actions");
		ActionSpace space = buildActionSpace(actions);

		List<String> elementLines = new ArrayList<>();
		for (Map<String, Object> el : space.elements()) {
			StringBuilder sb = new StringBuilder();
			sb.append('[').append(el.get("index")).append("] ");
			sb.append(el.getOrDefault("role", "control")).append(' ');
			sb.append(el.getOrDefault("label", ""));
			Object val = el.get("value");
			if (val != null && !String.valueOf(val).isBlank()) {
				sb.append(" · value=").append(val);
			}
			for (String attr : List.of("checked", "selected", "expanded")) {
				if (el.get(attr) != null) {
					sb.append(" · ").append(attr).append('=').append(el.get(attr));
				}
			}
			sb.append(" · ops=").append(el.get("operations"));
			if (el.get("options") instanceof List<?> opts && !opts.isEmpty()) {
				sb.append(" · options=[");
				int count = 0;
				for (Object o : opts) {
					if (o instanceof Map<?, ?> om) {
						if (count++ > 0) {
							sb.append(", ");
						}
						sb.append(om.get("index")).append('=').append(om.get("label"));
						if (count >= 12) {
							sb.append(", ...");
							break;
						}
					}
				}
				sb.append(']');
			}
			elementLines.add(sb.toString());
		}

		Map<String, Object> compact = new LinkedHashMap<>();
		compact.put("sessionId", snapshot.get("sessionId"));
		compact.put("url", snapshot.get("url"));
		compact.put("title", snapshot.get("title"));
		compact.put("activeTabId", snapshot.get("activeTabId"));
		compact.put("tabs", snapshot.get("tabs"));
		compact.put("hasPasswordField", Boolean.TRUE.equals(snapshot.get("hasPasswordField")));
		compact.put("scroll", snapshot.get("scroll"));
		compact.put("controlState", snapshot.get("controlState"));
		compact.put("elementCount", space.elements().size());
		compact.put("omittedActions", snapshot.getOrDefault("omitted_actions", 0));
		compact.put("elements", elementLines);
		compact.put("visibleText", snapshot.getOrDefault("text", ""));
		return compact;
	}

	public static String normalizeUrl(String raw) {
		String s = raw == null ? "" : raw.trim();
		if (s.isEmpty()) {
			throw new IllegalArgumentException("URL is required");
		}
		if (!s.matches("^[A-Za-z][A-Za-z0-9+.-]*://.*$")) {
			s = "https://" + s;
		}
		return s;
	}

	public static String fingerprint(Map<String, Object> state) {
		Map<String, Object> content = new TreeMap<>();
		content.put("url", state.get("url"));
		content.put("text", state.get("text"));
		content.put("actions", state.get("actions"));
		content.put("scroll", state.get("scroll"));
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-256");
			byte[] digest = md.digest(GSON.toJson(content).getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		} catch (Exception e) {
			return String.valueOf(Objects.hash(content));
		}
	}

	private static List<Map<String, Object>> collectTabs(RemoteBrowserSession session) {
		List<Map<String, Object>> tabs = new ArrayList<>();
		for (Map.Entry<String, Page> entry : session.getPlaywrightSession().getTabPages().entrySet()) {
			Page p = entry.getValue();
			if (p == null || p.isClosed()) {
				continue;
			}
			Map<String, Object> tab = new LinkedHashMap<>();
			tab.put("tabId", entry.getKey());
			try {
				tab.put("title", p.title());
			} catch (Exception ignored) {
				tab.put("title", "");
			}
			try {
				tab.put("url", p.url());
			} catch (Exception ignored) {
				tab.put("url", "");
			}
			tabs.add(tab);
		}
		return tabs;
	}

	private static void settleQuietly(Page page, Map<String, Object> action) {
		try {
			page.evaluate(SETTLE_JS, action);
		} catch (RuntimeException e) {
			classLogger.debug("Post-action settle interrupted (likely navigation): {}", e.getMessage());
		}
	}

	private static void sleepQuietly(long ms) {
		try {
			Thread.sleep(ms);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	@SuppressWarnings("unchecked")
	private static boolean isTransientEmptySpaSnapshot(Map<String, Object> info) {
		Object actionsObj = info.get("actions");
		if (actionsObj instanceof List<?> list) {
			for (Object item : list) {
				if (item instanceof Map<?, ?> m && m.containsKey("node")) {
					return false;
				}
			}
		}
		String text = String.valueOf(info.getOrDefault("text", "")).trim();
		return text.isEmpty() || "Page loaded.".equalsIgnoreCase(text);
	}

	/** Indexed element table plus per-operation target maps for Jev & atomic tools. */
	public record ActionSpace(List<Map<String, Object>> elements,
			Map<String, Map<String, Map<String, Object>>> targets, Map<String, Map<String, Object>> controls) {
	}
}
