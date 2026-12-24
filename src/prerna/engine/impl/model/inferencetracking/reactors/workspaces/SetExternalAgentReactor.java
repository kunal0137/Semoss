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

import java.util.Map;

import prerna.auth.User;
import prerna.project.api.IProject;
import prerna.project.impl.ProjectExternalAgent;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.reactor.agent.a2a.ExternalAgents;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.ReactorKeysEnum;
import prerna.sablecc2.om.nounmeta.NounMetadata;

/**
 * Changes where an external agent is, how it is signed in to and the guardrail
 * that checks its messages and replies. A saved token is kept only while the
 * address and the way to sign in stay the same.
 */
public class SetExternalAgentReactor extends AbstractReactor {

	public SetExternalAgentReactor() {
		this.keysToGet = new String[] { ReactorKeysEnum.WORKSPACE_ID.getKey(), ExternalAgentKeys.ADDRESS,
				ExternalAgentKeys.PROTOCOL, ExternalAgentKeys.AUTH_TYPE,
				ExternalAgentKeys.AUTH_HEADER, ExternalAgentKeys.AUTH_TOKEN, ExternalAgentKeys.TOKEN_ADDRESS,
				ExternalAgentKeys.CLIENT_ID, ExternalAgentKeys.SCOPE, ExternalAgentKeys.GUARDRAIL };
		this.keyRequired = new int[] { 1, 1, 0, 0, 0, 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		User user = requireUser();
		String workspaceId = this.keyValue.get(ReactorKeysEnum.WORKSPACE_ID.getKey());
		IProject project = ExternalAgentKeys.requireOwned(user, workspaceId);
		Connection saved = ProjectExternalAgent.read(project);
		Connection connection = ProjectExternalAgent.resolve(saved, ExternalAgentKeys.entered(this.keyValue));
		ProjectExternalAgent.requireUserCanSet(user, connection.address(), saved == null ? null : saved.address());
		// A connection that does not work is not saved over one that may
		ExternalAgents.test(connection);
		String guardrailId = ExternalAgentKeys.guardrail(user, this.keyValue.get(ExternalAgentKeys.GUARDRAIL),
				ProjectExternalAgent.readGuardrail(project), this.insight);
		ProjectExternalAgent.save(project, connection, guardrailId);
		ExternalAgentKeys.useGuardrail(user, workspaceId, guardrailId);
		return new NounMetadata(ExternalAgentKeys.describe(workspaceId, connection, guardrailId), PixelDataType.MAP);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		ReactorDefinition definition = super.getReactorDefinition().description("""
				Change the address, sign in and guardrail of an external agent, after checking that the agent answers \
				there. The user must own the agent. When only admins can connect external agents \
				(ADMIN_ONLY_WORKSPACE_EXTERNAL_AGENT), another owner can change the sign in but not the address.""")
				.key(ReactorKeysEnum.WORKSPACE_ID, "The external agent");
		ExternalAgentKeys.describe(definition, """
				The bearer token, the API key, or the OAuth client's secret. Leave it out, or send the mask \
				GetExternalAgent returns, to keep the saved one; a new address, way to sign in, token address or \
				client needs it again.""");
		return ExternalAgentKeys.describeGuardrail(definition, "Leave it out to keep the saved one.").output(Map.class, ExternalAgentKeys.OUTPUT_DESCRIPTION);
	}
}
