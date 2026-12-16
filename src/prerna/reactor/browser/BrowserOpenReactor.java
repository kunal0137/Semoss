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
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Opens or reuses the user's shared remote browser session, navigates to
 * {@code url} if supplied, and returns a compact indexed DOM snapshot.
 */
public class BrowserOpenReactor extends AbstractReactor {

	private static final String KEY_URL = "url";
	private static final String KEY_SESSION_ID = "session_id";

	public BrowserOpenReactor() {
		this.keysToGet = new String[] { KEY_URL, KEY_SESSION_ID };
		this.keyRequired = new int[] { 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		String url = BrowserReactorSupport.clean(this.keyValue.get(KEY_URL));
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));

		RemoteBrowserSession session = BrowserReactorSupport.openOrReuseSession(this.insight, sessionId, url);
		if (!url.isEmpty()) {
			session.setLastAgentStepSummary("");
			RemoteBrowserSessionManager.getInstance().sendControlState(session);
		}
		Map<String, Object> snapshot = RemoteBrowserFastSnapshot.observe(session);
		Map<String, Object> result = new LinkedHashMap<>(RemoteBrowserFastSnapshot.formatCompactSnapshot(snapshot));
		result.put("status", "ok");
		return new NounMetadata(result, PixelDataType.MAP);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Opens or reuses the user's live remote browser session, navigates to a URL, and returns a compact indexed snapshot of visible controls and text.")
				.key(KEY_URL, "URL to open. Bare hostnames like example.com are prefixed with https://. Optional when reusing an already-open session.")
				.key(KEY_SESSION_ID, "Optional existing remote browser session ID to reuse.");
	}
}
