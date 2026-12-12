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
import java.util.Map;

import prerna.collaboration.CollaborationPlaybookUtils;
import prerna.reactor.ReactorDefinition;
import prerna.sablecc2.om.nounmeta.NounMetadata;

// WorkSavePlaybook(category=["routing"], text=["Check Teams first for Horizon."]);
public class WorkSavePlaybookReactor extends AbstractCollaborationReactor {
	private static final String ID = "id";
	private static final String CATEGORY = "category";
	private static final String TEXT = "text";
	private static final String SCOPE_ENTITY_ID = "scopeEntityId";

	public WorkSavePlaybookReactor() {
		this.keysToGet = new String[] { ID, CATEGORY, TEXT, SCOPE_ENTITY_ID };
		this.keyRequired = new int[] { 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		Map<String, Object> input = new LinkedHashMap<>();
		String id = getString(ID);
		if (id != null) {
			input.put(ID, id);
		}
		String category = getString(CATEGORY);
		if (category != null) {
			input.put(CATEGORY, category);
		}
		String text = getString(TEXT);
		if (text != null) {
			input.put(TEXT, text);
		}
		String scope = getString(SCOPE_ENTITY_ID);
		if (scope != null) {
			input.put(SCOPE_ENTITY_ID, scope);
		}
		return mapResult(CollaborationPlaybookUtils.saveRule(getUser(), input));
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Creates or updates a confirmed Assistant Playbook rule for the owner")
				.key(ID, "Optional rule id when editing an existing rule")
				.key(CATEGORY, "routing, disambiguation, interaction, drafting, or guardrail")
				.key(TEXT, "Imperative behavioral rule text (<= 240 chars)")
				.key(SCOPE_ENTITY_ID, "Optional entity id to scope this rule to");
	}
}
