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
package prerna.reactor.agent.a2a;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.json.JSONException;
import org.json.JSONObject;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;

import prerna.io.connector.OAuthTokenProvider;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.project.impl.ProjectExternalAgent.OAuthClient;
import prerna.security.HttpHelperUtility;
import prerna.security.HttpStatusException;
import prerna.security.SecretRedactor;
import prerna.util.ValueUtils;

/**
 * Gets the access tokens of an agent that is signed in to as an OAuth client,
 * with the client credentials grant. A token is reused until it is about to
 * expire, also by the next message.
 * <p>
 * The token address comes from a person who need not be an admin, so it is called
 * with the same client as the agent itself: only at a public address or one an
 * admin listed, without following a redirect, and reading a limited amount.
 * </p>
 */
final class A2ASignIn {

	/** The sign ins in use. A changed address, client or secret makes a new one. */
	private static final Cache<Connection, A2ASignIn> SIGN_INS = CacheBuilder.newBuilder().maximumSize(500)
			.expireAfterAccess(1, TimeUnit.HOURS).build();

	/** How long the token address may stay silent. */
	private static final Timeout TOKEN_TIMEOUT = Timeout.ofSeconds(20);
	/** The most read of its answer. */
	private static final int MAX_TOKEN_ANSWER_BYTES = 256 * 1024;
	private static final int MAX_ERROR_CHARS = 300;

	private final OAuthClient client;
	private final OAuthTokenProvider inForm;
	private final OAuthTokenProvider inHeader;
	/** The one the token address took last. */
	private volatile OAuthTokenProvider current;

	private A2ASignIn(Connection connection) {
		client = connection.oauth();
		String secret = connection.authToken();
		Map<String, String> form = new HashMap<>(Map.of("grant_type", "client_credentials"));
		if (client.scope() != null) {
			form.put("scope", client.scope());
		}
		// The id and the secret are form encoded before they are joined (RFC 6749,
		// section 2.3.1)
		String basic = encode(client.clientId()) + ":" + encode(secret);
		inHeader = new Provider(client.tokenAddress(), Map.of("Accept", "application/json", "Authorization",
				"Basic " + Base64.getEncoder().encodeToString(basic.getBytes(StandardCharsets.UTF_8))), form);
		form.put("client_id", client.clientId());
		form.put("client_secret", secret);
		inForm = new Provider(client.tokenAddress(), Map.of("Accept", "application/json"), form);
		current = inForm;
	}

	/** The sign in of a connection with an OAuth client and its secret. */
	static A2ASignIn of(Connection connection) {
		A2ASignIn known = SIGN_INS.getIfPresent(connection);
		if (known != null) {
			return known;
		}
		A2ASignIn signIn = new A2ASignIn(connection);
		SIGN_INS.put(connection, signIn);
		return signIn;
	}

	/**
	 * A token that can be sent now.
	 *
	 * @throws A2AException when the token address cannot be reached or refuses the
	 *                      client
	 */
	String accessToken() {
		OAuthTokenProvider first = current;
		try {
			return first.getAccessToken();
		} catch (IllegalArgumentException e) {
			if (!refusesTheClient(e)) {
				throw failed(e);
			}
			// Some token addresses take the client only in the form, others only in the
			// header, and nothing says which
			OAuthTokenProvider second = first == inForm ? inHeader : inForm;
			try {
				String token = second.getAccessToken();
				current = second;
				return token;
			} catch (IllegalArgumentException other) {
				throw failed(other.getMessage().contains("invalid_client") ? e : other);
			}
		}
	}

	/** Drops a token the agent refused, so the next one is new. */
	void discard(String refusedToken) {
		current.discard(refusedToken);
	}

	private static boolean refusesTheClient(IllegalArgumentException e) {
		return e.getCause() instanceof HttpStatusException status
				&& (status.getStatusCode() == 400 || status.getStatusCode() == 401);
	}

	private static A2AException failed(IllegalArgumentException e) {
		// The provider puts its own words before the reason
		String reason = e.getCause() instanceof IllegalArgumentException cause ? cause.getMessage() : e.getMessage();
		return new A2AException("The sign in did not work. " + reason, e);
	}

	private static String encode(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	/** Requests tokens with the checks for an address a person entered. */
	private static final class Provider extends OAuthTokenProvider {

		Provider(String tokenAddress, Map<String, String> headers, Map<String, String> form) {
			super(tokenAddress, headers, form);
		}

		@Override
		protected String post(String url, Map<String, String> headers, byte[] form, ContentType contentType) {
			HttpPost request = new HttpPost(url);
			headers.forEach(request::setHeader);
			request.setEntity(new ByteArrayEntity(form, contentType));
			try (CloseableHttpClient http = HttpHelperUtility.getExternalAgentClient(TOKEN_TIMEOUT);
					ClassicHttpResponse response = http.executeOpen(null, request, null)) {
				String body = A2AClient.readBody(response, MAX_TOKEN_ANSWER_BYTES);
				int status = response.getCode();
				if (status / 100 != 2) {
					throw new HttpStatusException("The token address answered with the HTTP status " + status + reason(body),
							status);
				}
				return body;
			} catch (IOException e) {
				throw new IllegalArgumentException("The token address could not be reached: "
						+ (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()), e);
			}
		}

		/** What an OAuth error says, such as invalid_client. */
		private static String reason(String body) {
			try {
				JSONObject error = new JSONObject(body);
				String code = ValueUtils.trimToEmpty(error.optString("error"));
				String description = ValueUtils.trimToEmpty(error.optString("error_description"));
				String reason = code + (code.isEmpty() || description.isEmpty() ? "" : ", ") + description;
				return reason.isEmpty() ? ""
						: " (" + SecretRedactor.redactError(StringUtils.abbreviate(reason, MAX_ERROR_CHARS)) + ")";
			} catch (JSONException e) {
				return "";
			}
		}
	}
}
