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
import java.util.Optional;

import prerna.auth.User;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.remoteviewer.service.RemoteBrowserSession;
import prerna.remoteviewer.service.RemoteBrowserSessionManager;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Explicitly finishes and resets the user's active remote browser session.
 */
public class BrowserCloseReactor extends AbstractReactor {

	private static final String KEY_SESSION_ID = "session_id";

	public BrowserCloseReactor() {
		this.keysToGet = new String[] { KEY_SESSION_ID };
		this.keyRequired = new int[] { 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		User user = BrowserReactorSupport.requireUser(this.insight);
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));
		RemoteBrowserSessionManager mgr = RemoteBrowserSessionManager.getInstance();

		Optional<RemoteBrowserSession> opt = sessionId.isEmpty() ? mgr.getActiveUserSession(user)
				: mgr.getSession(sessionId);
		Map<String, Object> result = new LinkedHashMap<>();
		if (opt.isEmpty()) {
			result.put("status", "already_closed");
			return new NounMetadata(result, PixelDataType.MAP);
		}
		RemoteBrowserSession session = opt.get();
		if (!session.isOwnedBy(user)) {
			throw new SecurityException("Browser session does not belong to the current user");
		}
		mgr.finishSession(session);
		result.put("status", "closed");
		result.put("sessionId", session.getSessionId());
		return new NounMetadata(result, PixelDataType.MAP);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Closes and resets the user's active remote browser session when a browsing task is completely finished.")
				.key(KEY_SESSION_ID, "Optional remote browser session ID; defaults to the user's active session.");
	}
}
