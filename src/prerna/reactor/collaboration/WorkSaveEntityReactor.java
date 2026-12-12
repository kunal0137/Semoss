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
package prerna.reactor.collaboration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import prerna.collaboration.CollaborationEntityUtils;
import prerna.reactor.ReactorDefinition;
import prerna.sablecc2.om.nounmeta.NounMetadata;

// WorkSaveEntity(type=["workstream"], name=["Project Horizon"], summary=["Q4 launch"], aliases=["Horizon"]);
public class WorkSaveEntityReactor extends AbstractCollaborationReactor {
	private static final String ID = "id";
	private static final String TYPE = "type";
	private static final String NAME = "name";
	private static final String SUMMARY = "summary";
	private static final String ALIASES = "aliases";

	public WorkSaveEntityReactor() {
		this.keysToGet = new String[] { ID, TYPE, NAME, SUMMARY, ALIASES };
		this.keyRequired = new int[] { 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		Map<String, Object> input = new LinkedHashMap<>();
		String id = getString(ID);
		if (id != null) {
			input.put(ID, id);
		}
		String type = getString(TYPE);
		if (type != null) {
			input.put(TYPE, type);
		}
		String name = getString(NAME);
		if (name != null) {
			input.put(NAME, name);
		}
		String summary = getString(SUMMARY);
		if (summary != null) {
			input.put(SUMMARY, summary);
		}
		List<String> aliases = getNounAsStringList(ALIASES);
		if (aliases != null && !aliases.isEmpty()) {
			input.put(ALIASES, aliases);
		}
		return mapResult(CollaborationEntityUtils.saveEntity(getUser(), input));
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Creates or updates a confirmed Working Entity Map entry")
				.key(ID, "Optional entity id when editing")
				.key(TYPE, "person, workstream, source_anchor, or acronym")
				.key(NAME, "Canonical entity name")
				.key(SUMMARY, "Concise description (<= 200 chars)")
				.key(ALIASES, "Optional list of aliases");
	}
}
