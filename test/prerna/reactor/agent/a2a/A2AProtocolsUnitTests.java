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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

import org.apache.hc.core5.util.Timeout;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import prerna.project.impl.ProjectExternalAgent.AuthType;
import prerna.project.impl.ProjectExternalAgent.Connection;
import prerna.project.impl.ProjectExternalAgent.OAuthClient;
import prerna.project.impl.ProjectExternalAgent.Protocol;
import prerna.util.Constants;
import prerna.util.InternalUtility;

/** Checks both A2A versions over both transports, and signing in as an OAuth client. */
class A2AProtocolsUnitTests {

	/** A request the server took. */
	private record Taken(String method, String path, String version, String authorization, String body) {
		JSONObject json() {
			return new JSONObject(body);
		}
	}

	/** What the server answers with. */
	private record Answer(int status, String type, String body) {
		static Answer json(int status, JSONObject body) {
			return new Answer(status, "application/json", body.toString());
		}
	}

	private Properties savedCoreProp;
	private Properties rdfMap;
	private HttpServer server;
	private String host;
	private final List<Taken> taken = new CopyOnWriteArrayList<>();
	private Function<Taken, Answer> agent = request -> Answer.json(404, new JSONObject());

	@BeforeEach
	void start() throws IOException {
		savedCoreProp = InternalUtility.getCoreProp();
		rdfMap = new Properties();
		rdfMap.setProperty(Constants.EXTERNAL_AGENT_PRIVATE_HOSTS, "127.0.0.1");
		InternalUtility.setCoreProp(rdfMap);
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		server.createContext("/", this::answer);
		server.start();
		host = "http://127.0.0.1:" + server.getAddress().getPort();
	}

	@AfterEach
	void stop() {
		server.stop(0);
		InternalUtility.setCoreProp(savedCoreProp);
	}

	private void answer(HttpExchange exchange) throws IOException {
		Taken request = new Taken(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
				exchange.getRequestHeaders().getFirst("A2A-Version"),
				exchange.getRequestHeaders().getFirst("Authorization"),
				new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
		taken.add(request);
		Answer answer = agent.apply(request);
		byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", answer.type());
		exchange.sendResponseHeaders(answer.status(), bytes.length);
		exchange.getResponseBody().write(bytes);
		exchange.close();
	}

	// --- which way to call an agent -------------------------------------------

	@Test
	void theBestOfWhatACardOffersIsTaken() {
		JSONObject card = new JSONObject().put("name", "Both").put("protocolVersion", "0.3.0").put("url", host + "/old")
				.put("preferredTransport", "GRPC")
				.append("additionalInterfaces", new JSONObject().put("url", host + "/rest").put("transport", "HTTP+JSON"))
				.append("additionalInterfaces", new JSONObject().put("url", host + "/rpc").put("transport", "JSONRPC"));
		assertOffer(card, Protocol.JSONRPC_0_3, "/rpc");

		card.append("supportedInterfaces", offer("/old-rpc", "JSONRPC", "0.3"));
		card.append("supportedInterfaces", offer("/new-grpc", "GRPC", "1.0"));
		card.append("supportedInterfaces", offer("/new-rest", "HTTP+JSON", "1.0"));
		assertOffer(card, Protocol.HTTP_JSON_1_0, "/new-rest");

		card.append("supportedInterfaces", offer("/new-rpc", "JSONRPC", "1.0"));
		assertOffer(card, Protocol.JSONRPC_1_0, "/new-rpc");
	}

	@Test
	void aCardBeforeOneIsReadWithItsMainAddress() {
		JSONObject card = new JSONObject().put("name", "Old").put("url", host + "/a").put("protocolVersion", "0.3.0");
		assertOffer(card, Protocol.JSONRPC_0_3, "/a");
		assertOffer(card.put("preferredTransport", "HTTP+JSON"), Protocol.HTTP_JSON_0_3, "/a");
	}

	@Test
	void aCardThatOffersNothingSpokenHereSaysWhatItOffers() {
		URI at = URI.create(host);
		JSONObject grpc = new JSONObject().append("supportedInterfaces", offer("/g", "GRPC", "1.0"));
		assertTrue(assertThrows(A2AException.class, () -> A2AAgentCard.parse(grpc, at)).getMessage()
				.contains("A2A 1.0 over GRPC"));
		JSONObject noVersion = new JSONObject().put("url", host);
		assertTrue(assertThrows(A2AException.class, () -> A2AAgentCard.parse(noVersion, at)).getMessage()
				.contains("does not say which A2A version"));
		assertTrue(assertThrows(A2AException.class, () -> A2AAgentCard.parse(new JSONObject().put("name", "x"), at))
				.getMessage().contains("not the card"));
	}

	private void assertOffer(JSONObject card, Protocol protocol, String path) {
		A2AAgentCard read = A2AAgentCard.parse(card, URI.create(host));
		assertEquals(protocol, read.protocol());
		assertEquals(host + path, read.url().toString());
	}

	private JSONObject offer(String path, String binding, String version) {
		return new JSONObject().put("url", host + path).put("protocolBinding", binding).put("protocolVersion", version);
	}

	// --- messages in each version and transport --------------------------------

	@ParameterizedTest
	@EnumSource(Protocol.class)
	void aMessageGoesInTheShapeOfItsProtocol(Protocol protocol) throws Exception {
		agent = request -> success(protocol, task(protocol, "completed", "Hello"));

		try (A2AClient client = client(protocol)) {
			A2AReply reply = new A2AReply();
			reply.accept(client.sendMessage(card(protocol), message()));

			assertEquals("Hello", reply.text());
			assertEquals("t 1", reply.taskId());
			assertEquals("c", reply.contextId());
			assertEquals(A2AReply.State.COMPLETED, reply.state());
		}
		Taken request = taken.get(0);
		// 0.3 had no header for the version, and some agents refuse one that names it
		assertEquals(protocol.isLegacy() ? null : protocol.version(), request.version());
		JSONObject params = request.json();
		switch (protocol) {
		case JSONRPC_1_0 -> assertEquals("SendMessage", params.getString("method"));
		case JSONRPC_0_3 -> assertEquals("message/send", params.getString("method"));
		case HTTP_JSON_1_0 -> assertEquals("/agent/message:send", request.path());
		case HTTP_JSON_0_3 -> assertEquals("/agent/v1/message:send", request.path());
		}
		params = protocol.isHttpJson() ? params : params.getJSONObject("params");
		JSONObject message = params.getJSONObject("message");
		JSONObject part = message.getJSONArray(protocol == Protocol.HTTP_JSON_0_3 ? "content" : "parts").getJSONObject(0);
		assertEquals("Hi", part.getString("text"));
		boolean kinds = protocol == Protocol.JSONRPC_0_3;
		assertEquals(kinds ? "user" : "ROLE_USER", message.getString("role"));
		assertEquals(kinds, message.has("kind"));
		assertEquals(kinds, part.has("kind"));
		JSONObject configuration = params.getJSONObject("configuration");
		assertEquals(protocol.isLegacy() ? "{\"blocking\":false}" : "{\"returnImmediately\":true}",
				configuration.toString());
	}

	@ParameterizedTest
	@EnumSource(Protocol.class)
	void aTaskIsReadAndCanceled(Protocol protocol) throws Exception {
		agent = request -> success(protocol, bare(protocol, task(protocol, "input-required", "Hello")));

		try (A2AClient client = client(protocol)) {
			A2AReply reply = new A2AReply();
			reply.accept(client.getTask(card(protocol), "t 1"));
			assertEquals(A2AReply.State.INPUT_REQUIRED, reply.state());
			assertEquals("Hello", reply.text());
			client.cancelTask(card(protocol), "t 1");
		}
		if (protocol.isHttpJson()) {
			String tasks = protocol.isLegacy() ? "/agent/v1/tasks/t%201" : "/agent/tasks/t%201";
			assertEquals("GET " + tasks, taken.get(0).method() + " " + taken.get(0).path());
			assertEquals("POST " + tasks + ":cancel", taken.get(1).method() + " " + taken.get(1).path());
		} else {
			assertEquals(protocol.isLegacy() ? "tasks/get" : "GetTask", taken.get(0).json().getString("method"));
			assertEquals(protocol.isLegacy() ? "tasks/cancel" : "CancelTask", taken.get(1).json().getString("method"));
			assertEquals("t 1", taken.get(1).json().getJSONObject("params").getString("id"));
		}
	}

	@ParameterizedTest
	@EnumSource(Protocol.class)
	void aStreamIsReadInTheShapeOfItsProtocol(Protocol protocol) throws Exception {
		List<JSONObject> events = List.of(task(protocol, "working", null), piece(protocol, "Hel", false),
				piece(protocol, "lo", true), status(protocol, "completed"));
		agent = request -> {
			StringBuilder stream = new StringBuilder();
			events.forEach(event -> stream.append("data: ").append(success(protocol, event).body()).append("\n\n"));
			return new Answer(200, "text/event-stream", stream.toString());
		};

		A2AReply reply = new A2AReply();
		List<String> shown = new ArrayList<>();
		try (A2AClient client = client(protocol)) {
			client.streamMessage(card(protocol), message(), result -> {
				shown.add(reply.accept(result).text());
				return !reply.isDone();
			});
		}
		assertEquals("Hello", reply.text());
		assertTrue(reply.isDone());
		assertTrue(shown.containsAll(List.of("Hel", "lo")), shown.toString());
	}

	@Test
	void anAgentThatWantsKindsOverHttpGetsThem() throws Exception {
		agent = request -> request.json().getJSONObject("message").has("parts")
				? Answer.json(200, task(Protocol.JSONRPC_0_3, "completed", "Hello"))
				: Answer.json(400, new JSONObject().put("code", -32602).put("message", "message.parts must be an array"));

		try (A2AClient client = client(Protocol.HTTP_JSON_0_3)) {
			A2AReply reply = new A2AReply();
			reply.accept(client.sendMessage(card(Protocol.HTTP_JSON_0_3), message()));
			assertEquals("Hello", reply.text());
			client.sendMessage(card(Protocol.HTTP_JSON_0_3), message());
		}
		// once in each shape, and then only in the one it took
		assertEquals(3, taken.size());
	}

	@Test
	void aMessageRefusedInBothShapesKeepsTheFirstReason() throws Exception {
		agent = request -> request.json().getJSONObject("message").has("parts")
				? Answer.json(500, new JSONObject().put("message", "unknown exception"))
				: Answer.json(422, new JSONObject().put("message", "Task is in a terminal state"));

		try (A2AClient client = client(Protocol.HTTP_JSON_0_3)) {
			A2AException refused = assertThrows(A2AException.class,
					() -> client.sendMessage(card(Protocol.HTTP_JSON_0_3), message()));
			assertTrue(refused.refusesTheConversation());
			assertTrue(refused.getMessage().contains("terminal state"), refused.getMessage());
		}
	}

	@Test
	void aMessageAnAgentBeganWithIsNeverSentAgain() throws Exception {
		agent = request -> new Answer(200, "text/event-stream",
				"data: " + new JSONObject().put("message", new JSONObject().put("content", new JSONArray())) + "\n\ndata: "
						+ new JSONObject().put("error", new JSONObject().put("code", -32602).put("message", "no")) + "\n\n");

		try (A2AClient client = client(Protocol.HTTP_JSON_0_3)) {
			A2AException error = assertThrows(A2AException.class,
					() -> client.streamMessage(card(Protocol.HTTP_JSON_0_3), message(), result -> true));
			assertFalse(error.refusesTheConversation());
		}
		assertEquals(1, taken.size());
	}

	@Test
	void filesAndDataOfOlderMessagesAreShownLikeNewerOnes() {
		JSONObject kinds = new JSONObject().put("kind", "message").append("parts",
				new JSONObject().put("kind", "file").put("file", new JSONObject().put("name", "a.pdf").put("bytes", "AAAA")))
				.append("parts", new JSONObject().put("kind", "data").put("data", new JSONObject().put("a", 1)));
		JSONObject content = new JSONObject().put("message", new JSONObject().append("content",
				new JSONObject().put("data", new JSONObject().put("data", new JSONObject().put("a", 1)))));

		assertTrue(text(kinds).startsWith("[File: a.pdf]"), text(kinds));
		assertTrue(text(kinds).endsWith(text(content)));
		assertEquals("```json\n{\"a\": 1}\n```", text(content));
	}

	@Test
	void bothSpellingsOfCanceledEndATask() {
		for (String state : List.of("canceled", "TASK_STATE_CANCELLED")) {
			A2AReply reply = new A2AReply();
			reply.accept(A2ALegacy.toCurrent(
					new JSONObject().put("id", "t").put("status", new JSONObject().put("state", state))));
			assertEquals(A2AReply.State.CANCELED, reply.state());
		}
	}

	private static String text(JSONObject result) {
		A2AReply reply = new A2AReply();
		reply.accept(A2ALegacy.toCurrent(result));
		return reply.text();
	}

	// --- agents without a card ------------------------------------------------

	@ParameterizedTest
	@EnumSource(Protocol.class)
	void anAgentWithoutACardIsCheckedWithoutAMessage(Protocol protocol) {
		agent = request -> notFound(protocol);

		A2AAgentCard card = ExternalAgents.test(direct(protocol));

		assertEquals(protocol, card.protocol());
		assertFalse(card.streaming());
		assertEquals(1, taken.size());
		assertTrue(taken.get(0).path().contains("/tasks/") || taken.get(0).body().contains("ask"), taken.toString());
		assertFalse(taken.get(0).body().contains("message"));
	}

	@Test
	void anAgentThatAnswersWithOnlyTheMessageIsUnderstood() {
		agent = request -> new Answer(404, "application/json", "\"Task 't 1' not found.\"");

		assertEquals(Protocol.HTTP_JSON_1_0, ExternalAgents.test(direct(Protocol.HTTP_JSON_1_0)).protocol());

		agent = request -> new Answer(404, "application/json", "\"Nothing here\"");
		assertThrows(A2AException.class, () -> ExternalAgents.test(direct(Protocol.HTTP_JSON_1_0)));
	}

	@Test
	void anAgentThatSpeaksSomethingElseIsRefused() {
		List<Answer> others = List.of(new Answer(404, "text/html", "<html>Not here</html>"),
				new Answer(200, "text/html", "<html>A website</html>"), Answer.json(404, new JSONObject().put("detail", "Not Found")),
				Answer.json(500, new JSONObject().put("message", "Broken")));
		for (Answer other : others) {
			agent = request -> other;
			for (Protocol protocol : Protocol.values()) {
				assertThrows(A2AException.class, () -> ExternalAgents.test(direct(protocol)), other + " " + protocol);
			}
		}
		agent = request -> Answer.json(200, new JSONObject().put("jsonrpc", "2.0").put("error",
				new JSONObject().put("code", -32601).put("message", "Method not found")));
		String message = assertThrows(A2AException.class, () -> ExternalAgents.test(direct(Protocol.JSONRPC_0_3)))
				.getMessage();
		assertTrue(message.contains("does not take A2A 0.3 over JSON-RPC"), message);
		agent = request -> new Answer(404, "text/html", "");
		message = assertThrows(A2AException.class, () -> ExternalAgents.test(direct(Protocol.JSONRPC_1_0))).getMessage();
		assertTrue(message.contains("does not take A2A 1.0 over JSON-RPC"), message);
	}

	@Test
	void aSignInIsCheckedAlsoWhenTheCardIsOpen() {
		JSONObject card = new JSONObject().put("name", "A").append("supportedInterfaces",
				offer("/agent", "JSONRPC", "1.0"));
		agent = request -> request.method().equals("GET") ? Answer.json(200, card)
				: "Bearer good".equals(request.authorization()) ? notFound(Protocol.JSONRPC_1_0)
						: Answer.json(401, new JSONObject());

		assertDoesNotThrow(() -> ExternalAgents.test(new Connection(host, AuthType.BEARER, null, "good")));
		assertThrows(A2AException.class, () -> ExternalAgents.test(new Connection(host, AuthType.BEARER, null, "bad")));
		// an agent without a sign in is not asked anything
		taken.clear();
		ExternalAgents.test(new Connection(host, AuthType.NONE, null, null));
		assertEquals(1, taken.size());
	}

	// --- OAuth ----------------------------------------------------------------

	/** Hands out numbered tokens, and lets only the last one in. */
	private final class TokenServer implements Function<Taken, Answer> {
		private int tokens;
		private String lifetime = "3600";
		private boolean onlyInHeader;
		private int refuseNext;

		@Override
		public Answer apply(Taken request) {
			if (!request.path().equals("/token")) {
				if (refuseNext > 0) {
					refuseNext--;
					tokens += 100;
				}
				return ("Bearer token-" + tokens).equals(request.authorization()) ? notFound(Protocol.JSONRPC_1_0)
						: Answer.json(401, new JSONObject());
			}
			String form = URLDecoder.decode(request.body(), StandardCharsets.UTF_8);
			boolean signedIn = onlyInHeader ? request.authorization() != null && !form.contains("client_secret")
					: form.contains("client_id=client&") || form.contains("client_id=client");
			if (!signedIn || form.contains("client_secret=wrong")) {
				return Answer.json(401, new JSONObject().put("error", "invalid_client"));
			}
			return Answer.json(200,
					new JSONObject().put("access_token", "token-" + ++tokens).put("expires_in", lifetime));
		}

		long requests() {
			return taken.stream().filter(request -> request.path().equals("/token")).count();
		}
	}

	@Test
	void anAccessTokenIsUsedAgainByLaterMessages() {
		TokenServer tokens = new TokenServer();
		agent = tokens;

		ExternalAgents.test(oauth("secret-1", "read write"));
		ExternalAgents.test(oauth("secret-1", "read write"));

		assertEquals(1, tokens.requests());
		assertEquals("Bearer token-1", taken.get(1).authorization());
		String form = URLDecoder.decode(taken.get(0).body(), StandardCharsets.UTF_8);
		assertTrue(form.contains("grant_type=client_credentials") && form.contains("scope=read write"), form);
		// the secret goes to the token address alone
		assertTrue(taken.stream().filter(request -> !request.path().equals("/token"))
				.noneMatch(request -> request.toString().contains("secret-1")));
	}

	@Test
	void aTokenTheAgentRefusesIsReplacedOnce() {
		TokenServer tokens = new TokenServer();
		agent = tokens;
		ExternalAgents.test(oauth("secret-2", null));

		tokens.tokens = 7;
		assertDoesNotThrow(() -> ExternalAgents.test(oauth("secret-2", null)));
		assertEquals(2, tokens.requests());

		tokens.refuseNext = 2;
		String message = assertThrows(A2AException.class, () -> ExternalAgents.test(oauth("secret-2", null))).getMessage();
		assertTrue(message.contains("refused the sign in"), message);
		assertEquals(3, tokens.requests());
	}

	@Test
	void aTokenAddressThatWantsTheClientInTheHeaderGetsItThere() {
		TokenServer tokens = new TokenServer();
		tokens.onlyInHeader = true;
		agent = tokens;

		assertDoesNotThrow(() -> ExternalAgents.test(oauth("secret-3", null)));
		assertEquals(2, tokens.requests());
	}

	@Test
	void aRefusedClientSaysWhyAndNeverShowsTheSecret() {
		agent = new TokenServer();

		String message = assertThrows(A2AException.class, () -> ExternalAgents.test(oauth("wrong", null))).getMessage();
		assertTrue(message.contains("invalid_client"), message);
		assertFalse(message.contains("wrong"), message);
	}

	@Test
	void theTokenAddressMustNotBeInsideTheNetworkOrLeadElsewhere() {
		agent = request -> new Answer(302, "text/plain", "");
		assertTrue(assertThrows(A2AException.class, () -> ExternalAgents.test(oauth("secret-4", null))).getMessage()
				.contains("302"));

		Connection inside = new Connection(host, Protocol.JSONRPC_1_0, AuthType.OAUTH, null, "secret-5",
				new OAuthClient("https://127.0.0.2/token", "client", null));
		taken.clear();
		String message = assertThrows(A2AException.class, () -> ExternalAgents.test(inside)).getMessage();
		assertTrue(message.contains("private network"), message);
		assertTrue(taken.isEmpty());
	}

	private Connection oauth(String secret, String scope) {
		return new Connection(host + "/agent", Protocol.JSONRPC_1_0, AuthType.OAUTH, null, secret,
				new OAuthClient(host + "/token", "client", scope));
	}

	// --- helpers ----------------------------------------------------------------

	private Connection direct(Protocol protocol) {
		return new Connection(host + "/agent", protocol, AuthType.NONE, null, null, null);
	}

	private A2AClient client(Protocol protocol) {
		return new A2AClient(direct(protocol), Timeout.ofSeconds(5));
	}

	private A2AAgentCard card(Protocol protocol) {
		return A2AAgentCard.direct(URI.create(host + "/agent/"), protocol);
	}

	private static JSONObject message() {
		return new JSONObject()
				.put("message",
						new JSONObject().put("messageId", "m").put("role", "ROLE_USER").put("parts",
								new JSONArray().put(new JSONObject().put("text", "Hi"))))
				.put("configuration", new JSONObject().put("returnImmediately", true));
	}

	private static Answer success(Protocol protocol, JSONObject result) {
		return Answer.json(200, protocol.isHttpJson() ? result
				: new JSONObject().put("jsonrpc", "2.0").put("id", "1").put("result", result));
	}

	private static Answer notFound(Protocol protocol) {
		if (!protocol.isHttpJson()) {
			return Answer.json(200, new JSONObject().put("jsonrpc", "2.0").put("error",
					new JSONObject().put("code", -32001).put("message", "Task not found")));
		}
		JSONObject error = new JSONObject().put("message", "Task not found");
		return Answer.json(404, protocol.isLegacy() ? error
				: new JSONObject().put("error", error.put("code", 404).append("details",
						new JSONObject().put("reason", "TASK_NOT_FOUND"))));
	}

	/** A task as a message's result, in the shape of the protocol. */
	private static JSONObject task(Protocol protocol, String state, String text) {
		JSONObject task = new JSONObject().put("id", "t 1").put("contextId", "c").put("status",
				new JSONObject().put("state", state(protocol, state)));
		if (text != null) {
			task.append("artifacts", artifact(protocol, text));
		}
		return typed(protocol, "task", "task", task);
	}

	/** A task as the result of asking for it: 1.0 and HTTP+JSON do not wrap it. */
	private static JSONObject bare(Protocol protocol, JSONObject task) {
		return protocol == Protocol.JSONRPC_0_3 ? task : task.getJSONObject("task");
	}

	private static JSONObject piece(Protocol protocol, String text, boolean append) {
		return typed(protocol, "artifact-update", "artifactUpdate", new JSONObject().put("taskId", "t 1")
				.put("contextId", "c").put("append", append).put("artifact", artifact(protocol, text)));
	}

	private static JSONObject status(Protocol protocol, String state) {
		return typed(protocol, "status-update", "statusUpdate", new JSONObject().put("taskId", "t 1")
				.put("contextId", "c").put("status", new JSONObject().put("state", state(protocol, state))));
	}

	private static JSONObject artifact(Protocol protocol, String text) {
		JSONObject part = new JSONObject().put("text", text);
		return new JSONObject().put("artifactId", "a").append("parts",
				protocol == Protocol.JSONRPC_0_3 ? part.put("kind", "text") : part);
	}

	private static String state(Protocol protocol, String state) {
		return protocol == Protocol.JSONRPC_0_3 ? state : "TASK_STATE_" + state.toUpperCase().replace('-', '_');
	}

	private static JSONObject typed(Protocol protocol, String kind, String wrapper, JSONObject value) {
		return protocol == Protocol.JSONRPC_0_3 ? value.put("kind", kind) : new JSONObject().put(wrapper, value);
	}
}
