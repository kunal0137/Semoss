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
package prerna.engine.impl.model.inferencetracking.reactors.workspaces;

import prerna.auth.User;
import prerna.auth.utils.SecurityProjectUtils;
import prerna.project.impl.ProjectExternalAgent;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.reactor.ReactorDefinition;
import prerna.reactor.agent.a2a.ExternalAgents;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Adds an agent that runs outside the platform to the catalog. People find,
 * share and chat with it like any agent, and its messages go to its address over
 * A2A 1.0 or 0.3.
 *
 * <pre>
 * AddExternalAgent(name, description, address, authType, authHeader, authToken)
 * </pre>
 */
public class AddExternalAgentReactor extends AddWorkspaceReactor {

	public AddExternalAgentReactor() {
		this.keysToGet = new String[] { NAME, DESCRIPTION, ExternalAgentKeys.ADDRESS, ExternalAgentKeys.PROTOCOL, ExternalAgentKeys.AUTH_TYPE,
				ExternalAgentKeys.AUTH_HEADER, ExternalAgentKeys.AUTH_TOKEN, ExternalAgentKeys.TOKEN_ADDRESS,
				ExternalAgentKeys.CLIENT_ID, ExternalAgentKeys.SCOPE, ExternalAgentKeys.GUARDRAIL };
		this.keyRequired = new int[] { 1, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		User owner = requireUser();
		Connection connection = ProjectExternalAgent.resolve(null, ExternalAgentKeys.entered(this.keyValue));
		ExternalAgentKeys.requireUserCanAdd(owner, connection.address());
		// An agent that cannot be reached or spoken to is not added
		ExternalAgents.test(connection);
		String guardrailId = ExternalAgentKeys.guardrail(owner, this.keyValue.get(ExternalAgentKeys.GUARDRAIL), null,
				this.insight);
		return createWorkspace((user, project) -> {
			ProjectExternalAgent.save(project, connection, guardrailId);
			SecurityProjectUtils.setExternalAgent(user, project.getProjectId(), true);
			ExternalAgentKeys.useGuardrail(user, project.getProjectId(), guardrailId);
		});
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		ReactorDefinition definition = startDefinition().description("""
				Add an agent that runs outside the platform, called over A2A 1.0 or 0.3. It becomes a private agent \
				in the catalog that can be shared and chatted with; it keeps its own model, tools and steps. When only \
				admins can connect external agents (ADMIN_ONLY_WORKSPACE_EXTERNAL_AGENT), other users are refused.""")
				.key(NAME, "The agent's name here").key(DESCRIPTION, "What the agent is for");
		ExternalAgentKeys.describe(definition, ExternalAgentKeys.AUTH_TOKEN_DESCRIPTION);
		return ExternalAgentKeys.describeGuardrail(definition, "Defaults to none.")
				.output(String.class, "The new agent's workspace id");
	}
}
