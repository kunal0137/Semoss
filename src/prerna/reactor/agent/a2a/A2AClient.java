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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;

import javax.net.ssl.SSLException;

import org.apache.commons.lang3.StringUtils;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

import prerna.project.impl.ProjectExternalAgent;
import prerna.project.impl.ProjectExternalAgent.AuthType;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.security.HttpHelperUtility;
import prerna.util.ValueUtils;

/**
 * Calls one external agent over A2A 1.0 or 0.3, with JSON-RPC or HTTP+JSON:
 * reads its card, sends it messages, and reads and cancels its tasks. Messages
 * and results have the shapes of 1.0 JSON for the caller, whatever the agent
 * speaks.
 * <p>
 * The address comes from a person who need not be an admin, so the client only
 * connects to public addresses or ones an admin listed
 * ({@link HttpHelperUtility#getExternalAgentClient}), follows no redirect, reads
 * a limited amount, and sends the sign in only to the host the person entered.
 */
final class A2AClient implements Closeable {

	private static final String CARD_PATH = "/.well-known/agent-card.json";
	/** The version a card is asked for in, before it says what the agent speaks. */
	private static final String CARD_VERSION = "1.0";
	private static final String VERSION_HEADER = "A2A-Version";
	private static final String EVENT_STREAM = "text/event-stream";
	/** The most read of a card. */
	private static final int MAX_CARD_BYTES = 1024 * 1024;
	/** The most read of one answer, or of one event of a stream. */
	private static final int MAX_ANSWER_BYTES = 16 * 1024 * 1024;
	/** The most read of a whole stream. */
	private static final long MAX_STREAM_BYTES = 64L * 1024 * 1024;
	/** The most characters of an agent's own error text that are repeated. */
	private static final int MAX_ERROR_CHARS = 300;

	/** What is asked of an agent, by its JSON-RPC name in each version. */
	private enum Call {
		SEND("SendMessage", "message/send"), STREAM("SendStreamingMessage", "message/stream"),
		GET_TASK("GetTask", "tasks/get"), CANCEL_TASK("CancelTask", "tasks/cancel");

		private final String name;
		private final String legacyName;

		Call(String name, String legacyName) {
			this.name = name;
			this.legacyName = legacyName;
		}
	}

	private final Connection connection;
	private final URI address;
	private final CloseableHttpClient http;
	/** Where access tokens come from, or null for another sign in. */
	private final A2ASignIn signIn;
	/** Whether a 0.3 agent takes messages over HTTP+JSON in the shape with kinds. */
	private boolean takesKinds;

	/**
	 * A client for an agent.
	 *
	 * @param connection  where the agent is and how to sign in
	 * @param readTimeout how long to wait for each read of an answer
	 */
	A2AClient(Connection connection, Timeout readTimeout) {
		this.connection = connection;
		this.address = ProjectExternalAgent.requireUsableAddress(connection.address());
		this.signIn = connection.authType() == AuthType.OAUTH && !connection.isMissingToken() ? A2ASignIn.of(connection)
				: null;
		this.http = HttpHelperUtility.getExternalAgentClient(readTimeout);
	}

	/**
	 * Reads the agent's card. The address can be the one the card is under, the
	 * card's own, or the one messages go to; for the last, the card found above it
	 * must name that address, so another agent on the host is never taken for it.
	 * A connection that says what the agent speaks has no card to read.
	 *
	 * @return the card
	 * @throws A2AException when there is no card, or not one that can be used
	 */
	A2AAgentCard readCard() {
		if (connection.protocol() != null) {
			return A2AAgentCard.direct(address, connection.protocol());
		}
		String base = StringUtils.stripEnd(address.toString(), "/");
		if (base.endsWith(".json")) {
			JSONObject card = readCardAt(address);
			if (card == null) {
				throw noCard();
			}
			return usable(A2AAgentCard.parse(card, address));
		}
		boolean first = true;
		for (URI candidate : cardAddresses(base)) {
			JSONObject json = readCardAt(candidate);
			if (json != null) {
				if (first) {
					return usable(A2AAgentCard.parse(json, candidate));
				}
				try {
					A2AAgentCard card = A2AAgentCard.parse(json, candidate);
					if (base.equals(StringUtils.stripEnd(card.url().toString(), "/"))) {
						return usable(card);
					}
				} catch (A2AException e) {
					// the card of another agent on the host
				}
			}
			first = false;
		}
		throw noCard();
	}

	/** Under the address itself, then above it, then at the host's top. */
	private Set<URI> cardAddresses(String base) {
		Set<URI> candidates = new LinkedHashSet<>();
		candidates.add(URI.create(base + CARD_PATH));
		String path = StringUtils.stripEnd(StringUtils.defaultString(address.getRawPath()), "/");
		String host = base.substring(0, base.length() - path.length());
		if (path.lastIndexOf('/') > 0) {
			candidates.add(URI.create(host + path.substring(0, path.lastIndexOf('/')) + CARD_PATH));
		}
		candidates.add(URI.create(host + CARD_PATH));
		return candidates;
	}

	private A2AException noCard() {
		return new A2AException("No agent card was found at " + connection.address()
				+ ". Enter the address the agent's card is under or of the card itself, or choose what the agent speaks"
				+ " to call it without a card");
	}

	/** The JSON at an address, or null when there is none there. */
	private JSONObject readCardAt(URI uri) {
		HttpGet request = new HttpGet(uri);
		request.setHeader("Accept", ContentType.APPLICATION_JSON.getMimeType());
		request.setHeader(VERSION_HEADER, CARD_VERSION);
		return call(request, response -> {
			int status = response.getCode();
			if (status == 404 || status == 405 || status == 410) {
				return null;
			}
			requireSuccess(response, null, null);
			try {
				return new JSONObject(readBody(response, MAX_CARD_BYTES));
			} catch (JSONException e) {
				// a page of a website, for one
				return null;
			}
		});
	}

	/** Refuses a card whose messages go somewhere the sign in may not be sent. */
	private A2AAgentCard usable(A2AAgentCard card) {
		URI url;
		try {
			url = ProjectExternalAgent.requireUsableAddress(card.url().toString());
		} catch (IllegalArgumentException e) {
			throw new A2AException("The agent's card sends messages to " + card.url() + ", which cannot be used: "
					+ e.getMessage(), e);
		}
		if (connection.authType() != AuthType.NONE && !isEnteredHost(url)) {
			throw new A2AException("The agent's card sends messages to " + url.getHost()
					+ ", another host than the one entered, so the sign in is not sent there. Enter an address on "
					+ url.getHost());
		}
		return card;
	}

	/**
	 * Checks that the agent answers and takes the sign in, by asking for a task that
	 * does not exist. No message is sent, since one could make the agent act. The
	 * answer of an agent whose card was read is only looked at for the sign in, as
	 * its card already says what it speaks.
	 *
	 * @param card the agent's card
	 * @throws A2AException when the agent cannot be used
	 */
	void check(A2AAgentCard card) {
		boolean hasCard = connection.protocol() == null;
		if (hasCard && connection.authType() == AuthType.NONE) {
			return;
		}
		try {
			getTask(card, UUID.randomUUID().toString());
		} catch (A2AException e) {
			if (hasCard ? !e.refusesTheSignIn() : e.isAnswer()) {
				return;
			}
			if (!e.refusesTheProtocol()) {
				throw e;
			}
			throw new A2AException("The agent at " + address + " does not take " + card.protocol().label()
					+ ". Check the address, the version and the transport. " + e.getMessage(), e);
		}
	}

	/**
	 * Sends a message and waits for the agent's answer.
	 *
	 * @param card   the agent's card
	 * @param params the message and its configuration
	 * @return the result, holding a task or a message
	 */
	JSONObject sendMessage(A2AAgentCard card, JSONObject params) {
		return inItsShape(card, params, shaped -> request(card, Call.SEND, null, shaped));
	}

	/**
	 * Sends a message and gives each event of the agent's answer as it comes, until
	 * the stream ends or the reader has had enough.
	 *
	 * @param card   the agent's card
	 * @param params the message and its configuration
	 * @param reader takes each result, and returns false to stop reading
	 * @throws A2AException when the agent refuses the message or the stream breaks
	 */
	void streamMessage(A2AAgentCard card, JSONObject params, Predicate<JSONObject> reader) {
		AtomicBoolean began = new AtomicBoolean();
		inItsShape(card, params, shaped -> {
			try {
				stream(card, shaped, result -> {
					began.set(true);
					return reader.test(result);
				});
			} catch (A2AException e) {
				// The agent is at work, so nothing may send the message again
				throw began.get() ? new A2AException(e.getMessage(), e) : e;
			}
			return null;
		});
	}

	private void stream(A2AAgentCard card, JSONObject params, Predicate<JSONObject> reader) {
		HttpUriRequestBase request = build(card, Call.STREAM, null, params);
		request.setHeader("Accept", EVENT_STREAM);
		call(request, response -> {
			String type = response.getEntity() == null ? null : response.getEntity().getContentType();
			if (response.getCode() / 100 != 2 || type == null || !StringUtils.startsWithIgnoreCase(type, EVENT_STREAM)) {
				// An agent can answer at once, or refuse, with plain JSON
				reader.test(readAnswer(card, response));
				return null;
			}
			try (EventReader events = new EventReader(response.getEntity().getContent())) {
				String event;
				while ((event = events.next()) != null) {
					if (!reader.test(result(card, parse(event)))) {
						// Aborted rather than read to its end, which may never come
						request.abort();
						return null;
					}
				}
			}
			return null;
		});
	}

	/**
	 * Reads a task as it stands.
	 *
	 * @param card   the agent's card
	 * @param taskId the task
	 * @return the task
	 */
	JSONObject getTask(A2AAgentCard card, String taskId) {
		return request(card, Call.GET_TASK, taskId, null);
	}

	/**
	 * Asks the agent to cancel a task.
	 *
	 * @param card   the agent's card
	 * @param taskId the task
	 */
	void cancelTask(A2AAgentCard card, String taskId) {
		request(card, Call.CANCEL_TASK, taskId, null);
	}

	/**
	 * Sends a message in the shape the agent's version has. Over HTTP+JSON, 0.3 is
	 * written in two shapes: when the agent refuses the published one, which it does
	 * before doing anything, the message goes again in the other.
	 */
	private <T> T inItsShape(A2AAgentCard card, JSONObject params, Function<JSONObject, T> send) {
		if (!card.protocol().isLegacy()) {
			return send.apply(params);
		}
		if (!card.protocol().isHttpJson() || takesKinds) {
			return send.apply(A2ALegacy.withKinds(params));
		}
		try {
			return send.apply(A2ALegacy.withContent(params));
		} catch (A2AException refused) {
			if (!refused.refusesTheValues() || Thread.currentThread().isInterrupted()) {
				throw refused;
			}
			try {
				T result = send.apply(A2ALegacy.withKinds(params));
				takesKinds = true;
				return result;
			} catch (A2AException again) {
				// An agent that does not know this shape says nothing about the message
				throw again.isAnswer() ? again : refused;
			}
		}
	}

	private JSONObject request(A2AAgentCard card, Call call, String taskId, JSONObject params) {
		HttpUriRequestBase request = build(card, call, taskId, params);
		request.setHeader("Accept", ContentType.APPLICATION_JSON.getMimeType());
		return call(request, response -> readAnswer(card, response));
	}

	/** The request for a call: one about a task has its id, the others parameters. */
	private static HttpUriRequestBase build(A2AAgentCard card, Call call, String taskId, JSONObject params) {
		HttpUriRequestBase request;
		JSONObject body;
		if (card.protocol().isHttpJson()) {
			String base = StringUtils.stripEnd(card.url().toString(), "/");
			if (card.protocol().isLegacy()) {
				base += "/v1";
			} else if (card.tenant() != null) {
				base += "/" + pathPart(card.tenant());
			}
			URI uri = URI.create(base + switch (call) {
			case SEND -> "/message:send";
			case STREAM -> "/message:stream";
			case GET_TASK -> "/tasks/" + pathPart(taskId);
			case CANCEL_TASK -> "/tasks/" + pathPart(taskId) + ":cancel";
			});
			request = call == Call.GET_TASK ? new HttpGet(uri) : new HttpPost(uri);
			body = call == Call.GET_TASK ? null : params == null ? new JSONObject() : params;
		} else {
			JSONObject named = params == null ? new JSONObject().put("id", taskId) : params;
			if (card.tenant() != null) {
				named.put("tenant", card.tenant());
			}
			request = new HttpPost(card.url());
			body = new JSONObject().put("jsonrpc", "2.0").put("id", UUID.randomUUID().toString())
					.put("method", card.protocol().isLegacy() ? call.legacyName : call.name).put("params", named);
		}
		if (body != null) {
			request.setEntity(new StringEntity(body.toString(), ContentType.APPLICATION_JSON));
		}
		if (!card.protocol().isLegacy()) {
			// 0.3 had no such header, and agents of 1.0 take a request without it as 0.3
			request.setHeader(VERSION_HEADER, card.protocol().version());
		}
		return request;
	}

	/** A value as one part of a path. */
	private static String pathPart(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
	}

	/** What reads a response. */
	private interface ResponseReader<T> {
		T read(ClassicHttpResponse response) throws IOException;
	}

	/**
	 * Sends a request with the sign in, when it goes to the host entered. One that is
	 * refused with an access token is sent once more with a new one, since a token
	 * can end before its time.
	 */
	private <T> T call(HttpUriRequestBase request, ResponseReader<T> reader) {
		String host = null;
		try {
			URI uri = request.getUri();
			host = uri.getHost();
			boolean signsIn = connection.authToken() != null && isEnteredHost(uri);
			if (signsIn && signIn != null) {
				String accessToken = signIn.accessToken();
				request.setHeader("Authorization", "Bearer " + accessToken);
				try (ClassicHttpResponse response = http.executeOpen(null, request, null)) {
					if (response.getCode() != 401) {
						return reader.read(response);
					}
				}
				signIn.discard(accessToken);
				request.setHeader("Authorization", "Bearer " + signIn.accessToken());
			} else if (signsIn && connection.authType() == AuthType.BEARER) {
				request.setHeader("Authorization", "Bearer " + connection.authToken());
			} else if (signsIn && connection.authType() == AuthType.API_KEY) {
				request.setHeader(connection.authHeader(), connection.authToken());
			}
			try (ClassicHttpResponse response = http.executeOpen(null, request, null)) {
				return reader.read(response);
			}
		} catch (URISyntaxException e) {
			throw new A2AException("The agent's address is not a valid url", e);
		} catch (UnknownHostException e) {
			throw new A2AException("The host " + host + " was not found", e);
		} catch (SSLException e) {
			throw new A2AException("A secure connection to " + host + " could not be made: " + e.getMessage(), e);
		} catch (IOException e) {
			throw new A2AException("The agent at " + host + " could not be reached: " + reason(e), e);
		}
	}

	private static String reason(IOException e) {
		return e.getMessage() == null ? e.getClass().getSimpleName()
				: StringUtils.abbreviate(e.getMessage(), MAX_ERROR_CHARS);
	}

	/** Whether an address is on the host, port and scheme the person entered. */
	private boolean isEnteredHost(URI uri) {
		return address.getScheme().equalsIgnoreCase(uri.getScheme()) && address.getHost().equalsIgnoreCase(uri.getHost())
				&& port(address) == port(uri);
	}

	private static int port(URI uri) {
		return uri.getPort() >= 0 ? uri.getPort() : "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
	}

	/** The result of an answer. */
	private JSONObject readAnswer(A2AAgentCard card, ClassicHttpResponse response) throws IOException {
		String body = readBody(response, MAX_ANSWER_BYTES);
		requireSuccess(response, card, body);
		return result(card, parse(body));
	}

	private static JSONObject parse(String body) {
		try {
			return new JSONObject(body);
		} catch (JSONException e) {
			throw new A2AException("The agent's answer is not valid JSON", e);
		}
	}

	/** The result an answer or the event of a stream holds, in the shape of 1.0. */
	private static JSONObject result(A2AAgentCard card, JSONObject answer) {
		boolean httpJson = card.protocol().isHttpJson();
		JSONObject error = answer.optJSONObject("error");
		if (error != null) {
			throw agentError(error, httpJson ? httpCode(error, error.optInt("code")) : error.optInt("code"));
		}
		JSONObject result = httpJson ? answer : answer.optJSONObject("result");
		if (result == null) {
			throw new A2AException("The agent's answer holds no result");
		}
		return card.protocol().isLegacy() ? A2ALegacy.toCurrent(result) : result;
	}

	private static A2AException agentError(JSONObject error, int code) {
		String message = ValueUtils.trimToNull(error.optString("message", null));
		return new A2AException("The agent answered with an error: "
				+ (message == null ? "code " + code : StringUtils.abbreviate(message, MAX_ERROR_CHARS)), code, null);
	}

	/**
	 * The A2A code of an HTTP+JSON error: the one it holds, the reason 1.0 names, or
	 * else what its status stands for.
	 */
	private static int httpCode(JSONObject error, int status) {
		if (error.optInt("code") < 0) {
			return error.optInt("code");
		}
		JSONArray details = error.optJSONArray("details");
		for (int i = 0; details != null && i < details.length(); i++) {
			JSONObject detail = details.optJSONObject(i);
			switch (detail == null ? "" : detail.optString("reason")) {
			case "TASK_NOT_FOUND":
				return A2AException.TASK_NOT_FOUND;
			case "UNSUPPORTED_OPERATION":
				return A2AException.UNSUPPORTED_OPERATION;
			case "VERSION_NOT_SUPPORTED":
				return A2AException.VERSION_NOT_SUPPORTED;
			default:
				break;
			}
		}
		return switch (status) {
		case 400, 422 -> A2AException.INVALID_PARAMS;
		// A task that is not there, or a path that is not
		case 404 -> StringUtils.containsIgnoreCase(error.optString("message"), "task") ? A2AException.TASK_NOT_FOUND
				: A2AException.METHOD_NOT_FOUND;
		case 405 -> A2AException.METHOD_NOT_FOUND;
		case 501 -> A2AException.UNSUPPORTED_OPERATION;
		default -> A2AException.NO_CODE;
		};
	}

	/**
	 * Turns an answer that is not a success into an error a person can act on.
	 *
	 * @param card the card of the agent, or null while it is read
	 * @param body the answer, or null when it was not read
	 */
	private void requireSuccess(ClassicHttpResponse response, A2AAgentCard card, String body) {
		int status = response.getCode();
		if (status / 100 == 2) {
			return;
		}
		if (status == 401 || status == 403) {
			throw new A2AException(connection.authToken() == null
					? "The agent needs a sign in (" + status + "). Choose how to sign in to it"
					: "The agent refused the sign in (" + status + "). Check its " + switch (connection.authType()) {
					case API_KEY -> "API key";
					case OAUTH -> "client and scope";
					default -> "token";
					}, status == 401 ? A2AException.SIGN_IN_REFUSED : A2AException.NO_CODE, null);
		}
		if (status / 100 == 3) {
			throw new A2AException("The agent's address redirects somewhere else (" + status
					+ "). Check the address and the sign in, or enter the address it leads to");
		}
		boolean httpJson = card != null && card.protocol().isHttpJson();
		JSONObject error = null;
		if (body != null) {
			try {
				Object answer = new JSONTokener(body).nextValue();
				if (answer instanceof JSONObject holder) {
					// 0.3 over HTTP+JSON has the message by itself
					error = holder.optJSONObject("error") != null || !httpJson ? holder.optJSONObject("error") : holder;
				} else if (httpJson && body.stripLeading().startsWith("\"")) {
					// Some agents answer with nothing but the message
					error = new JSONObject().put("message", answer);
				}
			} catch (JSONException e) {
				// not an error of A2A
			}
		}
		if (error != null && (!httpJson || error.has("message"))) {
			throw agentError(error, httpJson ? httpCode(error, status) : error.optInt("code"));
		}
		// Nothing that takes messages is at the address
		boolean isMissing = status == 404 || status == 405;
		throw new A2AException("The agent answered with the HTTP status " + status,
				isMissing ? A2AException.METHOD_NOT_FOUND
						: httpJson ? httpCode(new JSONObject(), status) : A2AException.NO_CODE,
				null);
	}

	/** The text of a response, which must not be longer than allowed. */
	static String readBody(ClassicHttpResponse response, int maxBytes) throws IOException {
		HttpEntity entity = response.getEntity();
		if (entity == null) {
			return "";
		}
		try (InputStream content = entity.getContent()) {
			byte[] bytes = content.readNBytes(maxBytes + 1);
			if (bytes.length > maxBytes) {
				throw new A2AException("The agent's answer is too long");
			}
			return new String(bytes, StandardCharsets.UTF_8);
		}
	}

	@Override
	public void close() throws IOException {
		http.close();
	}

	/** Reads the data of the events of a server sent event stream. */
	static final class EventReader implements Closeable {

		private static final List<String> DATA_FIELD = List.of("data:", "data");

		private final InputStream in;
		private final byte[] buffer = new byte[8192];
		private int position;
		private int length;
		private long total;
		/** Whether the last line ended with a carriage return, so a line feed is part of it. */
		private boolean afterReturn;

		EventReader(InputStream in) {
			this.in = in;
		}

		/**
		 * The data of the next event that has any, its lines joined, or null at the
		 * end. An event cut off by the end of the stream is given too, since agents
		 * leave out the last blank line.
		 */
		String next() throws IOException {
			StringBuilder data = new StringBuilder();
			boolean hasData = false;
			String line;
			while ((line = readLine()) != null) {
				if (line.isEmpty()) {
					if (hasData && !data.toString().isBlank()) {
						return data.toString();
					}
					data.setLength(0);
					hasData = false;
				} else if (line.startsWith(DATA_FIELD.get(0)) || line.equals(DATA_FIELD.get(1))) {
					String value = line.length() <= 5 ? "" : line.substring(line.charAt(5) == ' ' ? 6 : 5);
					data.append(hasData ? "\n" : "").append(value);
					hasData = true;
					if (data.length() > MAX_ANSWER_BYTES) {
						throw new A2AException("The agent's answer is too long");
					}
				}
			}
			return hasData && !data.toString().isBlank() ? data.toString() : null;
		}

		/** The next line without its end, which is any of the three SSE allows. */
		private String readLine() throws IOException {
			ByteArrayOutputStream line = new ByteArrayOutputStream();
			int b;
			while ((b = read()) >= 0) {
				if (b == '\n') {
					if (afterReturn) {
						afterReturn = false;
						continue;
					}
					return line.toString(StandardCharsets.UTF_8);
				}
				afterReturn = b == '\r';
				if (afterReturn) {
					return line.toString(StandardCharsets.UTF_8);
				}
				line.write(b);
				if (line.size() > MAX_ANSWER_BYTES) {
					throw new A2AException("The agent's answer is too long");
				}
			}
			return line.size() == 0 ? null : line.toString(StandardCharsets.UTF_8);
		}

		private int read() throws IOException {
			if (position >= length) {
				length = in.read(buffer);
				position = 0;
				if (length <= 0) {
					length = 0;
					return -1;
				}
				total += length;
				if (total > MAX_STREAM_BYTES) {
					throw new A2AException("The agent's answer is too long");
				}
			}
			return buffer[position++] & 0xFF;
		}

		@Override
		public void close() throws IOException {
			in.close();
		}
	}
}
