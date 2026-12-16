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
package prerna.reactor.browser;

import java.util.LinkedHashMap;
import java.util.Map;

import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.remoteviewer.model.RemoteBrowserControlOwner;
import prerna.remoteviewer.service.RemoteBrowserFastSnapshot;
import prerna.remoteviewer.service.RemoteBrowserSession;
import prerna.remoteviewer.service.RemoteBrowserSessionManager;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Executes one validated browser action by observed element reference (or
 * navigation/scroll/key/tab control) and returns the refreshed compact snapshot.
 */
public class BrowserActReactor extends AbstractReactor {

	private static final String KEY_OPERATION = "operation";
	private static final String KEY_REF = "ref";
	private static final String KEY_SELECTOR = "selector";
	private static final String KEY_X = "x";
	private static final String KEY_Y = "y";
	private static final String KEY_TEXT = "text";
	private static final String KEY_URL = "url";
	private static final String KEY_KEY = "key";
	private static final String KEY_TAB_ID = "tab_id";
	private static final String KEY_SESSION_ID = "session_id";

	public BrowserActReactor() {
		this.keysToGet = new String[] { KEY_OPERATION, KEY_REF, KEY_SELECTOR, KEY_X, KEY_Y, KEY_TEXT, KEY_URL, KEY_KEY,
				KEY_TAB_ID, KEY_SESSION_ID };
		this.keyRequired = new int[] { 1, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		String op = BrowserReactorSupport.clean(this.keyValue.get(KEY_OPERATION)).toLowerCase();
		String ref = BrowserReactorSupport.clean(this.keyValue.get(KEY_REF));
		String selector = BrowserReactorSupport.clean(this.keyValue.get(KEY_SELECTOR));
		Double coordX = parseOptionalDouble(this.keyValue.get(KEY_X));
		Double coordY = parseOptionalDouble(this.keyValue.get(KEY_Y));
		String text = BrowserReactorSupport.clean(this.keyValue.get(KEY_TEXT));
		String url = BrowserReactorSupport.clean(this.keyValue.get(KEY_URL));
		String key = BrowserReactorSupport.clean(this.keyValue.get(KEY_KEY));
		String tabId = BrowserReactorSupport.clean(this.keyValue.get(KEY_TAB_ID));
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));

		RemoteBrowserSession session = BrowserReactorSupport.resolveExistingSession(this.insight, sessionId);
		if (session.getControlOwner() == RemoteBrowserControlOwner.HUMAN) {
			Map<String, Object> blocked = new LinkedHashMap<>();
			blocked.put("status", "human_in_control");
			blocked.put("sessionId", session.getSessionId());
			blocked.put("reason", session.getTakeoverReason());
			blocked.put("message",
					"Human currently has control of the browser. Call browser_takeover or wait for human handback before acting.");
			return new NounMetadata(blocked, PixelDataType.MAP);
		}

		// Direct full-Playwright fallback path (selector or viewport coordinates) when
		// the main LLM steps in for custom widgets not targeted by simplified DOM refs.
		boolean usePlaywrightFallback = !selector.isEmpty() || (coordX != null && coordY != null);
		if (usePlaywrightFallback) {
			Map<String, Object> executed = RemoteBrowserFastSnapshot.actWithPlaywright(session, op, selector, coordX,
					coordY, text, key);
			Map<String, Object> stepPayload = new LinkedHashMap<>();
			stepPayload.put("operation", op.toUpperCase());
			stepPayload.put("label", executed.getOrDefault("label", op));
			if (executed.get("rect") != null) {
				stepPayload.put("rect", executed.get("rect"));
			}
			session.setLastAgentStepSummary(op.toUpperCase() + " " + executed.getOrDefault("label", ""));
			RemoteBrowserSessionManager.getInstance().sendAgentStep(session, stepPayload);

			Map<String, Object> nextSnapshot = RemoteBrowserFastSnapshot.observe(session);
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("status", "ok");
			result.put("executed", executed);
			result.put("snapshot", RemoteBrowserFastSnapshot.formatCompactSnapshot(nextSnapshot));
			return new NounMetadata(result, PixelDataType.MAP);
		}

		Map<String, Object> snapshot = session.getLastFastSnapshot();
		if (snapshot == null) {
			snapshot = RemoteBrowserFastSnapshot.observe(session);
		}

		Map<String, Object> action;
		switch (op) {
		case "navigate" -> action = Map.of("kind", "navigate", "url", url);
		case "back", "forward", "reload" -> action = Map.of("kind", op);
		case "switch_tab" -> action = Map.of("kind", "switch_tab", "tabId", tabId);
		case "key", "press_key" -> action = Map.of("kind", "key", "key", key);
		case "wait" -> action = Map.of("kind", "wait", "ms", 300);
		case "scroll_down" -> action = Map.of("id", "scroll_down", "kind", "scroll", "delta", 560);
		case "scroll_up" -> action = Map.of("id", "scroll_up", "kind", "scroll", "delta", -560);
		case "click", "type", "fill", "type_text", "select" -> {
			if (ref.isEmpty()) {
				throw new IllegalArgumentException(
						"Provide element 'ref' from browser_snapshot, a Playwright 'selector', or ('x', 'y') coordinates for "
								+ op);
			}
			action = RemoteBrowserFastSnapshot.resolveActionByRef(snapshot, op, ref);
			if (action == null) {
				// Refresh once in case the snapshot was missing/stale and return fresh snapshot
				Map<String, Object> refreshed = RemoteBrowserFastSnapshot.observe(session);
				Map<String, Object> stale = new LinkedHashMap<>();
				stale.put("status", "stale_ref");
				stale.put("error", "Element ref '" + ref + "' not found for operation '" + op
						+ "' in current snapshot. Re-check updated elements.");
				stale.put("snapshot", RemoteBrowserFastSnapshot.formatCompactSnapshot(refreshed));
				return new NounMetadata(stale, PixelDataType.MAP);
			}
		}
		default -> throw new IllegalArgumentException("Unsupported browser operation: " + op);
		}

		Map<String, Object> executed;
		try {
			executed = RemoteBrowserFastSnapshot.act(session, action, snapshot, text);
		} catch (RemoteBrowserFastSnapshot.StalePageException staleEx) {
			Map<String, Object> refreshed = RemoteBrowserFastSnapshot.observe(session);
			Map<String, Object> stale = new LinkedHashMap<>();
			stale.put("status", "stale_page");
			stale.put("error", staleEx.getMessage());
			stale.put("snapshot", RemoteBrowserFastSnapshot.formatCompactSnapshot(refreshed));
			return new NounMetadata(stale, PixelDataType.MAP);
		}

		Map<String, Object> stepPayload = new LinkedHashMap<>();
		stepPayload.put("operation", op.toUpperCase());
		stepPayload.put("label", action.getOrDefault("label", op));
		if (executed.get("rect") != null) {
			stepPayload.put("rect", executed.get("rect"));
		}
		session.setLastAgentStepSummary(op.toUpperCase() + " " + action.getOrDefault("label", ""));
		RemoteBrowserSessionManager.getInstance().sendAgentStep(session, stepPayload);

		Map<String, Object> nextSnapshot = RemoteBrowserFastSnapshot.observe(session);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "ok");
		result.put("executed", executed);
		result.put("snapshot", RemoteBrowserFastSnapshot.formatCompactSnapshot(nextSnapshot));
		return new NounMetadata(result, PixelDataType.MAP);
	}

	private static Double parseOptionalDouble(String raw) {
		if (raw == null || raw.isBlank()) {
			return null;
		}
		try {
			return Double.parseDouble(raw.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Invalid numeric coordinate: " + raw);
		}
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Executes one browser action using a fast snapshot ref OR a full Playwright selector/coordinates, and returns the refreshed snapshot.")
				.key(KEY_OPERATION,
						"Action to execute: click, dblclick, hover, check, uncheck, type, select, scroll_down, scroll_up, key, wait, navigate, back, forward, reload, or switch_tab.")
				.key(KEY_REF, "Element index from the latest snapshot (e.g. '3' or '3:2' for select options).")
				.key(KEY_SELECTOR, "Full Playwright locator selector for fallback when ref isn't present (e.g. role=checkbox[name=\"American\"], text=American, css=li.pIav2d).")
				.key(KEY_X, "Viewport X coordinate for direct mouse click/hover/type fallback.")
				.key(KEY_Y, "Viewport Y coordinate for direct mouse click/hover/type fallback.")
				.key(KEY_TEXT, "Text to enter when operation is 'type' or option value/label when 'select' with selector.")
				.key(KEY_URL, "Target URL when operation is 'navigate'.")
				.key(KEY_KEY, "Key name (e.g. 'Enter', 'Escape', 'Tab') when operation is 'key'.")
				.key(KEY_TAB_ID, "Tab ID (e.g. 'tab-2') when operation is 'switch_tab'.")
				.key(KEY_SESSION_ID, "Optional remote browser session ID.");
	}
}
