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
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Captures a single-call atomic DOM snapshot (indexed elements, visible text,
 * tabs, and control ownership state) from the user's active browser session.
 */
public class BrowserSnapshotReactor extends AbstractReactor {

	private static final String KEY_MODE = "mode";
	private static final String KEY_SESSION_ID = "session_id";

	public BrowserSnapshotReactor() {
		this.keysToGet = new String[] { KEY_MODE, KEY_SESSION_ID };
		this.keyRequired = new int[] { 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		String mode = BrowserReactorSupport.clean(this.keyValue.get(KEY_MODE)).toLowerCase();
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));
		RemoteBrowserSession session = BrowserReactorSupport.resolveExistingSession(this.insight, sessionId);
		Map<String, Object> snapshot = RemoteBrowserFastSnapshot.observe(session);
		Map<String, Object> result = new LinkedHashMap<>(RemoteBrowserFastSnapshot.formatCompactSnapshot(snapshot));
		if ("full".equals(mode) || "aria".equals(mode)) {
			String aria = RemoteBrowserFastSnapshot.captureAriaSnapshot(session, 16_000);
			if (!aria.isBlank()) {
				result.put("ariaSnapshot", aria);
			}
		}
		result.put("status", "ok");
		return new NounMetadata(result, PixelDataType.MAP);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Captures a snapshot of the active remote browser page. Use mode='fast' (default) for compact indexed elements, or mode='full' to also include Playwright's full accessibility tree (ariaSnapshot) for complex widgets.")
				.key(KEY_MODE, "Optional snapshot detail: 'fast' (default) or 'full'/'aria' to include Playwright's full ariaSnapshot.")
				.key(KEY_SESSION_ID, "Optional remote browser session ID; defaults to the user's active session.");
	}
}
