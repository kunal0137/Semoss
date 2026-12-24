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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import prerna.auth.AccessPermissionEnum;
import prerna.auth.User;
import prerna.auth.access.EngineGrantee;
import prerna.auth.utils.AbstractSecurityUtils;
import prerna.auth.utils.CatalogAdminSettings;
import prerna.auth.utils.CatalogAdminSettings.Operation;
import prerna.auth.utils.CatalogDependencyRole;
import prerna.auth.utils.SecurityAdminUtils;
import prerna.auth.utils.SecurityCatalogDependencyUtils;
import prerna.auth.utils.SecurityCatalogDependencyUtils.Dependency;
import prerna.auth.utils.SecurityEngineAccessUtils;
import prerna.auth.utils.SecurityEngineUtils;
import prerna.auth.utils.SecurityProjectUtils;
import prerna.auth.utils.SecurityQueryUtils;
import prerna.engine.api.IEngine;
import prerna.om.Insight;
import prerna.project.api.IProject;
import prerna.project.impl.ProjectExternalAgent;
import prerna.project.impl.ProjectExternalAgent.AuthType;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.project.impl.ProjectExternalAgent.OAuthClient;
import prerna.project.impl.ProjectExternalAgent.Protocol;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.reactor.agent.a2a.A2AAgentCard;
import prerna.reactor.agent.a2a.ExternalAgentGuardrail;
import prerna.util.Constants;
import prerna.util.Utility;
import prerna.util.ValueUtils;

/**
 * The keys, checks and outputs the reactors for external agents share.
 */
final class ExternalAgentKeys {

	private static final Logger classLogger = LogManager.getLogger(ExternalAgentKeys.class);

	/** The agent's address. */
	static final String ADDRESS = "address";
	/** What the agent speaks at the address. */
	static final String PROTOCOL = "protocol";
	/** How to sign in to the agent. */
	static final String AUTH_TYPE = "authType";
	/** The header an API key goes in. */
	static final String AUTH_HEADER = "authHeader";
	/** The token, the API key or the OAuth client's secret. */
	static final String AUTH_TOKEN = "authToken";
	/** Where an OAuth client gets its access tokens. */
	static final String TOKEN_ADDRESS = "tokenAddress";
	/** The OAuth client's id. */
	static final String CLIENT_ID = "clientId";
	/** The scope the OAuth client asks for. */
	static final String SCOPE = "scope";

	/** The guardrail that checks what goes to the agent and comes back. */
	static final String GUARDRAIL = "guardrail";
	/** The value for no guardrail. */
	private static final String NO_GUARDRAIL = "none";

	private static final String ADDRESS_DESCRIPTION = """
			The agent's https address: the one its A2A card is under, the address of the card itself, or the \
			one its messages go to. With a protocol other than card it must be the one its messages go to.""";
	static final String AUTH_TOKEN_DESCRIPTION = """
			The bearer token, the API key, or the OAuth client's secret. It is never returned.""";
	private static final String PROTOCOL_DESCRIPTION = """
			What the agent speaks at the address: card to read it from the agent's card, or jsonrpc_1.0, \
			http_json_1.0, jsonrpc_0.3 or http_json_0.3 for an agent whose card cannot be read. Defaults to card.""";

	static final String OUTPUT_DESCRIPTION = """
			The agent's workspace_id, address, protocol, auth_type, auth_header, auth_token as a mask, \
			token_address, client_id and scope, and its guardrail and guardrail_name, empty for none""";

	private ExternalAgentKeys() {
	}

	/**
	 * Describes the keys of a connection.
	 *
	 * @param definition       the definition of a reactor that takes them
	 * @param tokenDescription what the reactor does with the token
	 * @return the definition
	 */
	static ReactorDefinition describe(ReactorDefinition definition, String tokenDescription) {
		return definition.key(ADDRESS, ADDRESS_DESCRIPTION).key(PROTOCOL, PROTOCOL_DESCRIPTION)
				.key(AUTH_TYPE, """
						How to sign in to the agent: none, bearer, api_key, or oauth for access tokens an OAuth client \
						gets with the client credentials grant. Defaults to none.""")
				.key(AUTH_HEADER, "The name of the header the API key goes in, for api_key")
				.key(AUTH_TOKEN, tokenDescription)
				.key(TOKEN_ADDRESS, "The https address access tokens come from, for oauth")
				.key(CLIENT_ID, "The OAuth client's id, for oauth").key(SCOPE, "The scope to ask for, for oauth");
	}

	/**
	 * The connection a person entered.
	 *
	 * @param keyValue the reactor's values
	 * @throws IllegalArgumentException when a value cannot be used
	 */
	static Connection entered(Map<String, String> keyValue) {
		AuthType authType = AuthType.of(keyValue.get(AUTH_TYPE));
		OAuthClient oauth = authType != AuthType.OAUTH ? null
				: new OAuthClient(keyValue.get(TOKEN_ADDRESS), keyValue.get(CLIENT_ID), keyValue.get(SCOPE));
		return new Connection(keyValue.get(ADDRESS), Protocol.of(keyValue.get(PROTOCOL)), authType,
				keyValue.get(AUTH_HEADER), keyValue.get(AUTH_TOKEN), oauth);
	}

	/**
	 * Describes the key of the guardrail.
	 *
	 * @param definition the definition of a reactor that saves it
	 * @param whenLeftOut what leaving it out does
	 * @return the definition
	 */
	static ReactorDefinition describeGuardrail(ReactorDefinition definition, String whenLeftOut) {
		return definition.key(GUARDRAIL, """
				The engine id of a guardrail that checks each message before it goes to the agent and each reply before \
				it is shown, or none. Text it blocks, or cannot check, goes no further, and replies do not stream. \
				""" + whenLeftOut);
	}

	/**
	 * The guardrail to save with a connection. One the agent does not have yet is
	 * tried first, since an agent whose guardrail cannot run answers nobody.
	 *
	 * @param entered the value a person sent, or null for none
	 * @param saved   the guardrail the agent has now, or null
	 * @return the guardrail's engine id, or null for none
	 * @throws IllegalArgumentException when it is not a guardrail the user can view,
	 *                                  or it cannot run
	 */
	static String guardrail(User user, String entered, String saved, Insight insight) {
		String guardrailId = entered == null ? saved : ValueUtils.trimToNull(entered);
		if (guardrailId == null || NO_GUARDRAIL.equalsIgnoreCase(guardrailId)) {
			return null;
		}
		if (guardrailId.equals(saved)) {
			return saved;
		}
		if (!SecurityEngineUtils.userCanViewEngine(user, guardrailId)
				|| SecurityEngineUtils.getEngineType(guardrailId) != IEngine.CATALOG_TYPE.GUARDRAIL) {
			throw new IllegalArgumentException("The guardrail does not exist, or you do not have access to it");
		}
		new ExternalAgentGuardrail(guardrailId, insight).requireRuns();
		return guardrailId;
	}

	/**
	 * Records that an agent uses its guardrail, and lets the agent's runs call it
	 * for people who have no access to it themselves when the user owns it.
	 */
	static void useGuardrail(User user, String workspaceId, String guardrailId) {
		String type = IEngine.CATALOG_TYPE.GUARDRAIL.name();
		SecurityCatalogDependencyUtils.recordAfterSave(workspaceId,
				() -> SecurityCatalogDependencyUtils.syncAutomaticDependencies(user, workspaceId,
						IProject.PROJECT_TYPE.WORKSPACE.name(), List.of(CatalogDependencyRole.GUARDRAIL),
						guardrailId == null ? List.of()
								: List.of(Dependency.automatic(guardrailId, type, CatalogDependencyRole.GUARDRAIL,
										"Checks the agent's messages and replies"))));
		if (guardrailId == null || !SecurityEngineUtils.userIsOwner(user, guardrailId) || SecurityEngineAccessUtils
				.getGranteePermission(EngineGrantee.ofApp(workspaceId), guardrailId, false) != null) {
			return;
		}
		try {
			SecurityEngineUtils.setEngineGranteePermission(user, workspaceId, IEngine.CATALOG_TYPE.PROJECT.name(),
					guardrailId, AccessPermissionEnum.READ_ONLY.getLevelName(), null);
		} catch (Exception e) {
			// People with access to the guardrail can still use the agent
			classLogger.warn("Agent {} could not be given access to guardrail {}", workspaceId, guardrailId, e);
		}
	}

	/**
	 * Refuses a user who could not add an external agent, before their address is
	 * called or saved.
	 */
	static void requireUserCanAdd(User user, String address) {
		if (AbstractSecurityUtils.adminSetPublisher() && !SecurityQueryUtils.userIsPublisher(user)) {
			AbstractReactor.throwUserNotPublisherError();
		}
		if (CatalogAdminSettings.adminOnly(IProject.PROJECT_TYPE.WORKSPACE, Operation.ADD)
				&& !SecurityAdminUtils.userIsAdmin(user)) {
			AbstractReactor.throwFunctionalityOnlyExposedForAdminsError();
		}
		ProjectExternalAgent.requireUserCanSet(user, address, null);
	}

	/**
	 * The project of an external agent the user owns.
	 *
	 * @throws IllegalArgumentException when it does not exist, is not an external
	 *                                  agent, or the user does not own it
	 */
	static IProject requireOwned(User user, String workspaceId) {
		if (ValueUtils.isBlank(workspaceId) || !SecurityProjectUtils.userIsOwner(user, workspaceId)) {
			throw new IllegalArgumentException(
					"The agent does not exist, or you are not an owner. Only an owner can change its connection");
		}
		return requireExternal(workspaceId);
	}

	/** The project of an external agent the user can edit. */
	static IProject requireEditable(User user, String workspaceId) {
		if (ValueUtils.isBlank(workspaceId) || !SecurityProjectUtils.userCanEditProject(user, workspaceId)) {
			throw new IllegalArgumentException("The agent does not exist, or you cannot edit it");
		}
		return requireExternal(workspaceId);
	}

	private static IProject requireExternal(String workspaceId) {
		IProject project = SecurityProjectUtils.isExternalAgent(workspaceId) ? Utility.getProject(workspaceId) : null;
		if (project == null) {
			throw new IllegalArgumentException("This is not an external agent");
		}
		return project;
	}

	/** A connection for its editors, with a saved token as its mask, and the agent's guardrail. */
	static Map<String, Object> describe(String workspaceId, Connection connection, String guardrailId) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("workspace_id", workspaceId);
		map.put("address", connection == null ? "" : connection.address());
		map.put("protocol", connection == null ? ProjectExternalAgent.CARD : describe(connection.protocol()));
		map.put("auth_type", connection == null ? "none" : connection.authType().value());
		map.put("auth_header", connection == null ? "" : ValueUtils.trimToEmpty(connection.authHeader()));
		map.put("auth_token", connection == null || connection.authToken() == null ? "" : Constants.SENSITIVE_INFO_MASK);
		OAuthClient oauth = connection == null ? null : connection.oauth();
		map.put("token_address", oauth == null ? "" : oauth.tokenAddress());
		map.put("client_id", oauth == null ? "" : oauth.clientId());
		map.put("scope", oauth == null ? "" : ValueUtils.trimToEmpty(oauth.scope()));
		map.put("guardrail", ValueUtils.trimToEmpty(guardrailId));
		map.put("guardrail_name", guardrailId == null ? ""
				: ValueUtils.trimToEmpty(SecurityEngineUtils.getEngineAliasForId(guardrailId)));
		return map;
	}

	private static String describe(Protocol protocol) {
		return protocol == null ? ProjectExternalAgent.CARD : protocol.value();
	}

	/** What an agent's card says, for the person connecting it. */
	static Map<String, Object> describe(A2AAgentCard card) {
		Map<String, Object> map = new LinkedHashMap<>();
		map.put("name", card.name());
		map.put("description", ValueUtils.trimToEmpty(card.description()));
		map.put("version", ValueUtils.trimToEmpty(card.version()));
		map.put("provider", ValueUtils.trimToEmpty(card.provider()));
		map.put("skills", card.skills());
		map.put("streaming", card.streaming());
		map.put("protocol", card.protocol().value());
		map.put("message_address", card.url().toString());
		return map;
	}
}
