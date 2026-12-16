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
 * Extracts structured visible text, headings, links, and/or tables from the
 * active remote browser page in one atomic evaluation.
 */
public class BrowserExtractReactor extends AbstractReactor {

	private static final String KEY_MODE = "mode";
	private static final String KEY_MAX_CHARS = "max_chars";
	private static final String KEY_SESSION_ID = "session_id";

	public BrowserExtractReactor() {
		this.keysToGet = new String[] { KEY_MODE, KEY_MAX_CHARS, KEY_SESSION_ID };
		this.keyRequired = new int[] { 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		String mode = BrowserReactorSupport.clean(this.keyValue.get(KEY_MODE));
		int maxChars = BrowserReactorSupport.parseBoundedInt(this.keyValue.get(KEY_MAX_CHARS),
				RemoteBrowserFastSnapshot.DEFAULT_EXTRACT_MAX_CHARS, 500, 50_000);
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));

		RemoteBrowserSession session = BrowserReactorSupport.resolveExistingSession(this.insight, sessionId);
		Map<String, Object> extracted = new LinkedHashMap<>(RemoteBrowserFastSnapshot.extract(session, mode, maxChars));
		extracted.put("status", "ok");
		return new NounMetadata(extracted, PixelDataType.MAP);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Extracts structured visible text, headings, links, and/or tables from the current remote browser page.")
				.key(KEY_MODE, "What to extract: all, text, headings, links, or tables. Defaults to all.")
				.key(KEY_MAX_CHARS, "Maximum characters of visible text to return (500..50000). Defaults to 12000.")
				.key(KEY_SESSION_ID, "Optional remote browser session ID.");
	}
}
