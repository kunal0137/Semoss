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
import prerna.remoteviewer.service.RemoteBrowserFastSnapshot;
import prerna.remoteviewer.service.RemoteBrowserSession;
import prerna.remoteviewer.service.RemoteBrowserSessionManager;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.PixelOperationType;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Hands live browser control to the human operator inside Playground's sidebar
 * (for login, 2FA, CAPTCHA, approvals, or manual navigation) while preserving
 * the shared browser session, cookies, and tabs.
 */
public class BrowserTakeoverReactor extends AbstractReactor {

	private static final String KEY_REASON = "reason";
	private static final String KEY_START_URL = "start_url";
	private static final String KEY_SESSION_ID = "session_id";

	public BrowserTakeoverReactor() {
		this.keysToGet = new String[] { KEY_REASON, KEY_START_URL, KEY_SESSION_ID };
		this.keyRequired = new int[] { 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		String reason = BrowserReactorSupport.clean(this.keyValue.get(KEY_REASON));
		if (reason.isEmpty()) {
			reason = "Human interaction requested in the remote browser.";
		}
		String startUrl = BrowserReactorSupport.clean(this.keyValue.get(KEY_START_URL));
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));

		RemoteBrowserSession session = BrowserReactorSupport.openOrReuseSession(this.insight, sessionId, startUrl);
		session.requestHumanTakeover(reason);
		RemoteBrowserSessionManager.getInstance().sendControlState(session);

		String currentUrl = "";
		try {
			Map<String, Object> snap = RemoteBrowserFastSnapshot.observe(session);
			currentUrl = String.valueOf(snap.getOrDefault("url", ""));
		} catch (Exception ignored) {
		}

		Map<String, Object> result = new LinkedHashMap<>();
		result.put("status", "ui_required");
		result.put("mode", "takeover");
		result.put("sessionId", session.getSessionId());
		result.put("reason", reason);
		result.put("currentUrl", currentUrl);
		result.put("instructions",
				"The live browser sidebar is now under your control. Complete the needed step and click 'Give Back to Playground' to resume.");
		return new NounMetadata(result, PixelDataType.MAP, PixelOperationType.OPERATION);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Pauses the Playground agent and opens the live remote browser sidebar for human takeover (login, 2FA, CAPTCHA, confirmation), returning control and fresh page state when the user clicks Give Back.")
				.key(KEY_REASON, "Short explanation shown to the user describing what they should complete before giving control back.")
				.key(KEY_START_URL, "Optional URL to open if no browser session is active yet.")
				.key(KEY_SESSION_ID, "Optional active remote browser session ID to attach to.");
	}
}
