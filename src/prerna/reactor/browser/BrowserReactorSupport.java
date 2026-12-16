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

import java.util.Optional;

import prerna.auth.User;
import prerna.om.Insight;
import prerna.remoteviewer.service.RemoteBrowserFastSnapshot;
import prerna.remoteviewer.service.RemoteBrowserSession;
import prerna.remoteviewer.service.RemoteBrowserSessionManager;

/** Shared session-lookup and parameter helpers for Browser Agent MCP reactors. */
final class BrowserReactorSupport {

	private BrowserReactorSupport() {
	}

	static User requireUser(Insight insight) {
		User user = insight == null ? null : insight.getUser();
		if (user == null || user.getPrimaryLoginToken() == null) {
			throw new IllegalStateException("An authenticated user is required for browser tools");
		}
		return user;
	}

	static RemoteBrowserSession resolveExistingSession(Insight insight, String sessionId) {
		User user = requireUser(insight);
		RemoteBrowserSessionManager mgr = RemoteBrowserSessionManager.getInstance();
		if (sessionId != null && !sessionId.isBlank()) {
			Optional<RemoteBrowserSession> byId = mgr.getSession(sessionId.trim());
			if (byId.isPresent()) {
				RemoteBrowserSession s = byId.get();
				if (!s.isOwnedBy(user)) {
					throw new SecurityException("Browser session does not belong to the current user");
				}
				return s;
			}
		}
		return mgr.getActiveUserSession(user).orElseThrow(
				() -> new IllegalStateException("No active browser session. Call browser_open with a URL first."));
	}

	static RemoteBrowserSession openOrReuseSession(Insight insight, String sessionId, String url) {
		User user = requireUser(insight);
		String normalizedUrl = (url == null || url.isBlank()) ? "" : RemoteBrowserFastSnapshot.normalizeUrl(url);
		if (sessionId != null && !sessionId.isBlank()) {
			Optional<RemoteBrowserSession> byId = RemoteBrowserSessionManager.getInstance().getSession(sessionId.trim());
			if (byId.isPresent() && byId.get().isOwnedBy(user)) {
				return RemoteBrowserSessionManager.getInstance().getOrCreateUserSession(user, normalizedUrl, 0, 0);
			}
		}
		return RemoteBrowserSessionManager.getInstance().getOrCreateUserSession(user, normalizedUrl, 0, 0);
	}

	static String clean(String value) {
		if (value == null) {
			return "";
		}
		String s = value.trim();
		if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
			return s.substring(1, s.length() - 1).trim();
		}
		return s;
	}

	static int parseBoundedInt(String raw, int defaultValue, int min, int max) {
		String s = clean(raw);
		if (s.isEmpty()) {
			return defaultValue;
		}
		try {
			int val = Integer.parseInt(s);
			return Math.max(min, Math.min(max, val));
		} catch (NumberFormatException e) {
			return defaultValue;
		}
	}
}
