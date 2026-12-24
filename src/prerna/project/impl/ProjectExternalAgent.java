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
package prerna.project.impl;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipOutputStream;

import org.apache.commons.io.FileUtils;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import prerna.auth.User;
import prerna.auth.utils.CatalogAdminSettings;
import prerna.auth.utils.SecurityAdminUtils;
import prerna.cluster.util.ClusterUtil;
import prerna.project.api.IProject;
import prerna.sablecc2.om.execptions.SemossPixelException;
import prerna.sablecc2.om.nounmeta.NounMetadata;
import prerna.security.SecretRedactor;
import prerna.security.UrlAccessRules;
import prerna.util.Constants;
import prerna.util.InternalUtility;
import prerna.util.Utility;
import prerna.util.ValueUtils;
import prerna.util.ZipUtils;

/**
 * The address and sign in of an external agent: a WORKSPACE project that stands
 * for an agent running outside the platform, which is called over A2A. They
 * live on the project smss ({@link IProject#A2A_ENDPOINT},
 * {@link IProject#A2A_AUTH_TYPE}, {@link IProject#A2A_AUTH_HEADER} and
 * {@link IProject#A2A_AUTH_TOKEN}), so they survive a restart and reach the
 * cluster, and never in the agent's CONFIG_JSON, which everyone who can use the
 * agent reads.
 * <p>
 * Reactors and endpoints call it after they check the user, and project reactor
 * code cannot use it (see {@link prerna.util.SemossClassLoader}).
 */
public final class ProjectExternalAgent {

	private static final Logger classLogger = LogManager.getLogger(ProjectExternalAgent.class);

	/** What a header name may hold. */
	private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9!#$%&'*+.^_`|~-]{1,100}");

	/** Headers the client sets itself, so an API key cannot go in one. */
	private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "content-type",
			"transfer-encoding", "connection", "accept", "accept-encoding", "expect", "te", "trailer", "upgrade",
			"proxy-authorization", "a2a-version", "a2a-extensions");

	/** The longest of any value kept. */
	private static final int MAX_VALUE_CHARS = 8000;

	/**
	 * What an agent speaks at an address: a version of A2A over a transport. The
	 * constants are in the order they are chosen in when an agent offers several.
	 */
	public enum Protocol {
		/** A2A 1.0 over JSON-RPC. */
		JSONRPC_1_0("1.0", "JSONRPC"),
		/** A2A 1.0 over plain HTTP requests with JSON. */
		HTTP_JSON_1_0("1.0", "HTTP+JSON"),
		/** A2A 0.3 over JSON-RPC. */
		JSONRPC_0_3("0.3", "JSONRPC"),
		/** A2A 0.3 over plain HTTP requests with JSON. */
		HTTP_JSON_0_3("0.3", "HTTP+JSON");

		private final String version;
		private final String binding;

		Protocol(String version, String binding) {
			this.version = version;
			this.binding = binding;
		}

		/** The A2A version, as the agents write it. */
		public String version() {
			return version;
		}

		/** Whether messages have the shapes A2A had before 1.0. */
		public boolean isLegacy() {
			return "0.3".equals(version);
		}

		/** Whether each call is a request of its own, and not JSON-RPC. */
		public boolean isHttpJson() {
			return "HTTP+JSON".equals(binding);
		}

		/** The value stored on the smss and used by the reactors, such as jsonrpc_1.0. */
		public String value() {
			return (isHttpJson() ? "http_json_" : "jsonrpc_") + version;
		}

		/** The name for messages, such as A2A 1.0 over JSON-RPC. */
		public String label() {
			return "A2A " + version + " over " + (isHttpJson() ? "HTTP+JSON" : "JSON-RPC");
		}

		/**
		 * The protocol a value names.
		 *
		 * @param value one of the values, or card or blank for the one the agent's
		 *              card names
		 * @return the protocol, or null to read it from the card
		 * @throws IllegalArgumentException for any other value
		 */
		public static Protocol of(String value) {
			String name = ValueUtils.trimToNull(value);
			if (name == null || CARD.equalsIgnoreCase(name)) {
				return null;
			}
			for (Protocol protocol : values()) {
				if (protocol.value().equalsIgnoreCase(name)) {
					return protocol;
				}
			}
			throw new IllegalArgumentException(
					"The protocol must be card, jsonrpc_1.0, http_json_1.0, jsonrpc_0.3 or http_json_0.3");
		}

		/**
		 * The protocol an agent's card names, or null for one that is not spoken here.
		 *
		 * @param version the A2A version, with or without a patch number
		 * @param binding the transport, such as JSONRPC
		 */
		public static Protocol of(String version, String binding) {
			for (Protocol protocol : values()) {
				boolean sameVersion = protocol.isLegacy() ? version.equals("0.3") || version.startsWith("0.3.")
						: version.equals("1") || version.startsWith("1.");
				if (sameVersion && protocol.binding.equalsIgnoreCase(binding)) {
					return protocol;
				}
			}
			return null;
		}
	}

	/** The value for a protocol that is read from the agent's card. */
	public static final String CARD = "card";

	/** How an external agent is signed in to. */
	public enum AuthType {
		/** No sign in. */
		NONE,
		/** A token sent as {@code Authorization: Bearer}. */
		BEARER,
		/** A key sent in a header the agent names. */
		API_KEY,
		/** Access tokens an OAuth client gets with its id and secret. */
		OAUTH;

		/** The value stored on the smss and used by the reactors. */
		public String value() {
			return name().toLowerCase(Locale.ROOT);
		}

		/**
		 * The type a value names.
		 *
		 * @param value none, bearer, api_key or oauth; blank is none
		 * @return the type
		 * @throws IllegalArgumentException for any other value
		 */
		public static AuthType of(String value) {
			String name = ValueUtils.trimToNull(value);
			if (name == null) {
				return NONE;
			}
			for (AuthType type : values()) {
				if (type.value().equalsIgnoreCase(name)) {
					return type;
				}
			}
			throw new IllegalArgumentException("The sign in must be none, bearer, api_key or oauth");
		}
	}

	/**
	 * The OAuth client an agent is signed in to with. Its secret is the
	 * connection's token.
	 *
	 * @param tokenAddress where access tokens come from
	 * @param clientId     the client's id
	 * @param scope        the scope asked for, or null for none
	 */
	public record OAuthClient(String tokenAddress, String clientId, String scope) {

		/**
		 * Trims and checks the values.
		 *
		 * @throws IllegalArgumentException when the token address cannot be used, or a
		 *                                  value is missing or too long
		 */
		public OAuthClient {
			tokenAddress = ValueUtils.requireNonBlank(tokenAddress, "Enter the token address").trim();
			requireUsable(tokenAddress, "The token address");
			clientId = ValueUtils.requireNonBlank(clientId, "Enter the client ID").trim();
			scope = ValueUtils.trimToNull(scope);
			if (clientId.length() > MAX_VALUE_CHARS || (scope != null && scope.length() > MAX_VALUE_CHARS)) {
				throw new IllegalArgumentException("The client ID or the scope is too long");
			}
		}
	}

	/**
	 * Where an external agent is and how to sign in to it. The values are trimmed
	 * and checked when the record is made. A sign in can be missing its token, as
	 * after an import, since exports leave it out.
	 *
	 * @param address    the agent's address. With a protocol it is the one messages
	 *                   go to; without one it is the one the agent's card is under,
	 *                   or the address of the card itself
	 * @param protocol   what the agent speaks at the address, or null to read its
	 *                   card
	 * @param authType   how to sign in
	 * @param authHeader the header an API key goes in, null for the other types
	 * @param authToken  the token, the key or the OAuth client's secret, or null
	 * @param oauth      the OAuth client, null for the other types
	 */
	public record Connection(String address, Protocol protocol, AuthType authType, String authHeader, String authToken,
			OAuthClient oauth) {

		/**
		 * Trims and checks the values.
		 *
		 * @throws IllegalArgumentException when the address or the header cannot be
		 *                                  used, or a value is missing or too long
		 */
		public Connection {
			address = ValueUtils.requireNonBlank(address, "Enter the agent's address").trim();
			requireUsableAddress(address);
			authType = authType == null ? AuthType.NONE : authType;
			authHeader = authType == AuthType.API_KEY ? requireHeader(authHeader) : null;
			authToken = authType == AuthType.NONE ? null : ValueUtils.trimToNull(authToken);
			if (authToken != null
					&& (authToken.length() > MAX_VALUE_CHARS || authToken.chars().anyMatch(c -> c < 0x20 || c == 0x7F))) {
				throw new IllegalArgumentException("The token is too long or holds characters a header cannot carry");
			}
			if (authType != AuthType.OAUTH) {
				oauth = null;
			} else if (oauth == null) {
				throw new IllegalArgumentException("Enter the token address and the client ID");
			}
		}

		/** A connection to an agent whose card is read, without an OAuth client. */
		public Connection(String address, AuthType authType, String authHeader, String authToken) {
			this(address, null, authType, authHeader, authToken, null);
		}

		/** Whether the agent needs a token and none is saved. */
		public boolean isMissingToken() {
			return authType != AuthType.NONE && authToken == null;
		}

		/** The same connection with another token. */
		private Connection withToken(String token) {
			return new Connection(address, protocol, authType, authHeader, token, oauth);
		}

		/**
		 * Whether a token entered for another connection is for this one too: it goes
		 * to the same agent in the same way, and an OAuth secret to the same token
		 * address for the same client.
		 */
		private boolean takesTokenOf(Connection other) {
			return address.equals(other.address) && authType == other.authType
					&& Objects.equals(authHeader, other.authHeader)
					&& (oauth == null || (oauth.tokenAddress().equals(other.oauth.tokenAddress())
							&& oauth.clientId().equals(other.oauth.clientId())));
		}

		/** The connection for logs, with the token masked. */
		@Override
		public String toString() {
			return "Connection[address=" + address + ", protocol=" + protocol + ", authType=" + authType
					+ ", authHeader=" + authHeader + ", authToken="
					+ (authToken == null ? null : Constants.SENSITIVE_INFO_MASK) + ", oauth=" + oauth + "]";
		}

		private static String requireHeader(String header) {
			String name = ValueUtils.trimToNull(header);
			if (name == null) {
				throw new IllegalArgumentException("Enter the name of the header the API key goes in");
			}
			if (!HEADER_NAME.matcher(name).matches() || RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
				throw new IllegalArgumentException("An API key cannot go in the header " + name);
			}
			return name;
		}
	}

	private ProjectExternalAgent() {
	}

	/**
	 * Refuses an address an external agent cannot have: it must be an absolute
	 * https url with a host, and no user, query or fragment. Plain http is only for
	 * hosts an admin listed ({@link UrlAccessRules#isPrivateAgentHost}). Where the
	 * host leads is checked when it is called.
	 *
	 * @param address the address
	 * @return the address as a uri
	 * @throws IllegalArgumentException when the address cannot be used
	 */
	public static URI requireUsableAddress(String address) {
		return requireUsable(address, "The agent's address");
	}

	/** Checks an address a person entered; what says which one, for the errors. */
	private static URI requireUsable(String address, String what) {
		URI uri;
		try {
			uri = new URI(address);
		} catch (URISyntaxException e) {
			throw new IllegalArgumentException(what + " is not a valid url");
		}
		boolean https = "https".equalsIgnoreCase(uri.getScheme());
		if ((!https && !"http".equalsIgnoreCase(uri.getScheme())) || ValueUtils.isBlank(uri.getHost())
				|| address.length() > MAX_VALUE_CHARS) {
			throw new IllegalArgumentException(what + " must be a full url, such as https://agent.example.com");
		}
		if (!https && !UrlAccessRules.isPrivateAgentHost(uri.getHost())) {
			throw new IllegalArgumentException(what + " must start with https://");
		}
		if (uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
			throw new IllegalArgumentException(
					what + " cannot hold a user, a query or a fragment. Put keys in the sign in instead");
		}
		return uri;
	}

	/**
	 * The connection a project's smss holds.
	 *
	 * @param project the project
	 * @return the connection, or null when it has none
	 * @throws IllegalArgumentException when the stored values cannot be used
	 */
	public static Connection read(IProject project) {
		return project == null ? null : read(project.getExternalAgentSettings());
	}

	/**
	 * The guardrail that checks an external agent's messages and replies.
	 *
	 * @param project the project
	 * @return the guardrail's engine id, or null for none
	 */
	public static String readGuardrail(IProject project) {
		return project == null ? null
				: ValueUtils.trimToNull(project.getExternalAgentSettings().getProperty(IProject.A2A_GUARDRAIL));
	}

	/** The connection smss properties hold, or null when they have none. */
	private static Connection read(Properties smss) {
		String address = smss == null ? null : ValueUtils.trimToNull(smss.getProperty(IProject.A2A_ENDPOINT));
		if (address == null) {
			return null;
		}
		AuthType authType = AuthType.of(smss.getProperty(IProject.A2A_AUTH_TYPE));
		OAuthClient oauth = authType != AuthType.OAUTH ? null
				: new OAuthClient(smss.getProperty(IProject.A2A_OAUTH_ENDPOINT),
						smss.getProperty(IProject.A2A_OAUTH_CLIENT), smss.getProperty(IProject.A2A_OAUTH_SCOPE));
		return new Connection(address, Protocol.of(smss.getProperty(IProject.A2A_PROTOCOL)), authType,
				smss.getProperty(IProject.A2A_AUTH_HEADER), smss.getProperty(IProject.A2A_AUTH_TOKEN), oauth);
	}

	/**
	 * The connection to use for values a person entered over the ones saved. The
	 * saved token is used when they sent its mask, or none, and the address and the
	 * way to sign in are still the ones it was saved for. A token is never carried
	 * to another address.
	 *
	 * @param saved   the project's connection now, or null for a new agent
	 * @param entered the connection entered, whose token can be its mask or null
	 * @return the connection
	 * @throws IllegalArgumentException when the sign in needs a token and there is
	 *                                  none to use
	 */
	public static Connection resolve(Connection saved, Connection entered) {
		Connection connection = Constants.SENSITIVE_INFO_MASK.equals(entered.authToken()) ? entered.withToken(null)
				: entered;
		if (!connection.isMissingToken()) {
			return connection;
		}
		if (saved != null && !saved.isMissingToken() && connection.takesTokenOf(saved)) {
			return connection.withToken(saved.authToken());
		}
		String what = switch (connection.authType()) {
		case API_KEY -> "API key";
		case OAUTH -> "client secret";
		default -> "token";
		};
		throw new IllegalArgumentException(saved != null && !saved.isMissingToken()
				? "Enter the " + what + " again, because the address or the sign in changed"
				: "Enter the " + what);
	}

	/**
	 * Refuses connecting an external agent when only admins can
	 * ({@link CatalogAdminSettings#adminOnlyExternalAgent()}). An owner who is not
	 * an admin can still keep the address their agent has.
	 *
	 * @param user           the signed in user
	 * @param address        the address asked for
	 * @param currentAddress the address the agent has now, or null
	 * @throws SemossPixelException when the user cannot set the address
	 */
	public static void requireUserCanSet(User user, String address, String currentAddress) {
		if (address == null || address.equals(currentAddress) || !CatalogAdminSettings.adminOnlyExternalAgent()
				|| SecurityAdminUtils.userIsAdmin(user)) {
			return;
		}
		SemossPixelException exception = new SemossPixelException(
				NounMetadata.getErrorNounMessage("Only admins can connect an external agent"));
		exception.setContinueThreadOfExecution(false);
		throw exception;
	}

	/**
	 * Checks the smss of an uploaded project. One with an external agent's address
	 * must be an agent, its values must be usable, and the user must be able to
	 * connect it.
	 *
	 * @param user           the signed in user
	 * @param smss           the uploaded smss
	 * @param currentProject the project the upload replaces, or null
	 * @return whether the uploaded project is an external agent
	 * @throws IllegalArgumentException when the values cannot be used
	 * @throws SemossPixelException     when the user cannot connect the agent
	 */
	public static boolean requireUserCanUpload(User user, Properties smss, IProject currentProject) {
		if (ValueUtils.isBlank(smss.getProperty(IProject.A2A_ENDPOINT))) {
			return false;
		}
		if (IProject.PROJECT_TYPE.fromSmss(smss) != IProject.PROJECT_TYPE.WORKSPACE) {
			throw new IllegalArgumentException("Only an agent can have an external agent's address");
		}
		Connection uploaded = read(smss);
		Properties currentSmss = currentProject == null ? null : currentProject.getSmssProp();
		requireUserCanSet(user, uploaded.address(),
				currentSmss == null ? null : ValueUtils.trimToNull(currentSmss.getProperty(IProject.A2A_ENDPOINT)));
		return true;
	}

	/**
	 * Refuses new smss content that changes an external agent's address or sign in,
	 * or adds them to another project. They are changed on the agent's page, which
	 * checks the address and drops the token when it changes.
	 *
	 * @param project the project, with its smss as it is now
	 * @param newSmss the smss properties to save, as the project reads them
	 * @throws IllegalAccessException when one of the values changes
	 */
	public static void requireSmssKeepsConnection(IProject project, Properties newSmss) throws IllegalAccessException {
		Properties currentSmss = project.getSmssProp();
		for (String key : IProject.A2A_SETTINGS) {
			String current = currentSmss == null ? null : ValueUtils.trimToNull(currentSmss.getProperty(key));
			if (!Objects.equals(current, ValueUtils.trimToNull(newSmss.getProperty(key)))) {
				throw new IllegalAccessException(
						"The smss cannot change " + key + ". Change an external agent's connection on its page");
			}
		}
	}

	/**
	 * Saves an external agent's address, sign in and guardrail on its project's
	 * smss. The loaded project follows, the token is recorded for redaction, and the
	 * smss is pushed to the cluster.
	 *
	 * @param project     the project
	 * @param connection  the connection
	 * @param guardrailId the guardrail that checks its messages and replies, or null
	 *                    for none
	 * @throws IllegalArgumentException when the smss cannot be written
	 */
	public static void save(IProject project, Connection connection, String guardrailId) {
		Map<String, String> values = new LinkedHashMap<>();
		values.put(IProject.A2A_ENDPOINT, connection.address());
		values.put(IProject.A2A_PROTOCOL, connection.protocol() == null ? "" : connection.protocol().value());
		values.put(IProject.A2A_AUTH_TYPE, connection.authType().value());
		values.put(IProject.A2A_AUTH_HEADER, Objects.requireNonNullElse(connection.authHeader(), ""));
		values.put(IProject.A2A_AUTH_TOKEN, Objects.requireNonNullElse(connection.authToken(), ""));
		OAuthClient oauth = connection.oauth();
		values.put(IProject.A2A_OAUTH_ENDPOINT, oauth == null ? "" : oauth.tokenAddress());
		values.put(IProject.A2A_OAUTH_CLIENT, oauth == null ? "" : oauth.clientId());
		values.put(IProject.A2A_OAUTH_SCOPE, oauth == null || oauth.scope() == null ? "" : oauth.scope());
		values.put(IProject.A2A_GUARDRAIL, Objects.requireNonNullElse(guardrailId, ""));

		String projectId = project.getProjectId();
		try {
			InternalUtility.changePropertiesFileValue(project.getSmssFilePath(), values, false);
		} catch (IOException e) {
			classLogger.error("Could not write the external agent to the smss file of project {}: {}", projectId,
					e.getMessage(), e);
			throw new IllegalArgumentException("The agent's connection could not be saved: " + e.getMessage());
		}
		Properties smssProp = project.getSmssProp();
		if (smssProp != null) {
			values.forEach(smssProp::setProperty);
		}
		// A2A_AUTH_TOKEN is a sensitive key, so error text that holds it is redacted
		Properties saved = new Properties();
		saved.putAll(values);
		SecretRedactor.recordSecrets(projectId, saved);
		ClusterUtil.pushProjectSmss(projectId);
	}

	/**
	 * Adds a project's smss to an export's zip, at its top level, without the token
	 * of an external agent: an export can go to anyone, and the token is for this
	 * agent's owner. Whoever imports it enters their own.
	 *
	 * @param smss the smss file
	 * @param zos  the open zip
	 * @throws IOException when the file cannot be read or added
	 */
	public static void addSmssToZip(File smss, ZipOutputStream zos) throws IOException {
		if (ValueUtils.isBlank(Utility.loadProperties(smss.getAbsolutePath()).getProperty(IProject.A2A_AUTH_TOKEN))) {
			ZipUtils.addToZipFile(smss, zos);
			return;
		}
		// A copy under the same name, so the entry keeps it. It is made in a folder
		// only this server's user can read
		Path folder = Files.createTempDirectory("agent-export");
		try {
			File copy = folder.resolve(smss.getName()).toFile();
			FileUtils.copyFile(smss, copy);
			InternalUtility.changePropertiesFileValue(copy.getAbsolutePath(), IProject.A2A_AUTH_TOKEN, "");
			ZipUtils.addToZipFile(copy, zos);
		} finally {
			FileUtils.deleteDirectory(folder.toFile());
		}
	}
}
