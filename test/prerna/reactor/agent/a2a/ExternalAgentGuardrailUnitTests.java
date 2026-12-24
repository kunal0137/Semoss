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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Function;

import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.sun.net.httpserver.HttpServer;

import prerna.auth.utils.SecurityEngineUtils;
import prerna.engine.api.IGuardrailReactorFunctionEngine;
import prerna.engine.impl.model.Room;
import prerna.engine.impl.model.RoomMessageStore;
import prerna.project.api.IProject;
import prerna.reactor.agent.AgentHarnessResult;
import prerna.reactor.agent.AgentRunContext;
import prerna.reactor.agent.config.AgentConfig;
import prerna.reactor.agent.run.AgentRunConversation;
import prerna.reactor.agent.stream.AgentRunStreamService;
import prerna.sablecc2.om.NounStore;
import prerna.sablecc2.om.nounmeta.GuardrailNounMetadata;
import prerna.util.Constants;
import prerna.util.InternalUtility;
import prerna.util.Utility;

/** The guardrail alone, and in the harness between a person and an agent. */
class ExternalAgentGuardrailUnitTests {

	private static final String GUARDRAIL = "guardrail-1";
	private static final GuardrailNounMetadata PASS = new GuardrailNounMetadata(true, "", Map.of());

	private final List<String> checked = new ArrayList<>();
	private final List<String> sent = new ArrayList<>();
	private final AgentRunStreamService streams = mock(AgentRunStreamService.class);
	private MockedStatic<Utility> utility;
	private MockedStatic<SecurityEngineUtils> engines;
	private Properties savedCoreProp;
	private HttpServer server;

	@BeforeEach
	void start() {
		savedCoreProp = InternalUtility.getCoreProp();
		Properties rdfMap = new Properties();
		rdfMap.setProperty(Constants.EXTERNAL_AGENT_PRIVATE_HOSTS, "127.0.0.1");
		InternalUtility.setCoreProp(rdfMap);
		utility = mockStatic(Utility.class, CALLS_REAL_METHODS);
		engines = mockStatic(SecurityEngineUtils.class);
		engines.when(() -> SecurityEngineUtils.getEngineAliasForId(GUARDRAIL)).thenReturn("House rules");
	}

	@AfterEach
	void stop() {
		utility.close();
		engines.close();
		if (server != null) {
			server.stop(0);
		}
		InternalUtility.setCoreProp(savedCoreProp);
	}

	@Test
	void blockedTextStopsWithoutBeingRepeated() {
		guardrail(text -> new GuardrailNounMetadata(false, "masked " + text, Map.of("reason", text)));
		ExternalAgentGuardrail guardrail = new ExternalAgentGuardrail(GUARDRAIL, null);

		String message = assertThrows(IllegalStateException.class, () -> guardrail.requireMayBeSent("a secret"))
				.getMessage();
		assertEquals("The message was not sent, because the guardrail House rules blocked it", message);
		assertEquals("The agent's reply is not shown, because the guardrail House rules blocked it",
				assertThrows(IllegalStateException.class, () -> guardrail.requireMayBeShown("a secret")).getMessage());
	}

	@Test
	void aJudgeThatFailsIsNotAVerdict() {
		for (boolean pass : new boolean[] { true, false }) {
			guardrail(text -> new GuardrailNounMetadata(pass, text,
					Map.of(GuardrailNounMetadata.JUDGE_ERROR_VERDICT_KEY, pass ? "PASS" : "BLOCK")));
			assertCannotRun();
		}
		guardrail(text -> {
			throw new IllegalArgumentException("the model is gone");
		});
		assertCannotRun();
		utility.when(() -> Utility.getGuardrailEngine(GUARDRAIL)).thenThrow(new IllegalArgumentException("deleted"));
		assertCannotRun();
	}

	private static void assertCannotRun() {
		ExternalAgentGuardrail guardrail = new ExternalAgentGuardrail(GUARDRAIL, null);
		String message = assertThrows(IllegalStateException.class, () -> guardrail.requireMayBeSent("hi")).getMessage();
		assertTrue(message.startsWith("The message was not sent, because the guardrail House rules could not run"),
				message);
		assertThrows(IllegalArgumentException.class, guardrail::requireRuns);
	}

	@Test
	void aGuardrailThatRefusesTheTrialStillRuns() {
		guardrail(text -> new GuardrailNounMetadata(false, text, Map.of()));

		assertDoesNotThrow(() -> new ExternalAgentGuardrail(GUARDRAIL, null).requireRuns());
	}

	@Test
	void aBlockedMessageNeverReachesTheAgent() throws Exception {
		guardrail(text -> new GuardrailNounMetadata(false, text, Map.of()));

		String message = assertThrows(IllegalStateException.class, () -> run(replying("hello"))).getMessage();
		assertTrue(message.startsWith("The message was not sent"), message);
		assertEquals(List.of("question"), checked);
		assertEquals(List.of(), sent);
	}

	@Test
	void aReplyIsCheckedBeforeItIsShown() throws Exception {
		guardrail(text -> PASS);

		assertEquals("hello", run(replying("hello")).getFinalText());
		assertEquals(List.of("question", "hello"), checked);
		verify(streams, never()).acceptEnvelope(anyString(), any());
		verify(streams).completeActiveMessage(eq("run-1"), anyString(), eq("hello"));
	}

	@Test
	void withoutAGuardrailTheReplyShowsAsItComes() throws Exception {
		assertEquals("hello", run(replying("hello"), null).getFinalText());
		assertEquals(List.of(), checked);
		verify(streams).acceptEnvelope(eq("run-1"), any());
	}

	@Test
	void aBlockedReplyIsNotShown() throws Exception {
		guardrail(text -> "question".equals(text) ? PASS : new GuardrailNounMetadata(false, text, Map.of()));

		for (JSONObject answer : List.of(replying("bad words"), task("TASK_STATE_FAILED", "bad words"),
				task("TASK_STATE_INPUT_REQUIRED", "bad words"), error("bad words"))) {
			String message = assertThrows(IllegalStateException.class, () -> run(answer)).getMessage();
			assertTrue(message.startsWith("The agent's reply is not shown"), message);
			assertFalse(message.contains("bad words"), message);
		}
		assertEquals(4, sent.size());
		verify(streams, never()).acceptEnvelope(anyString(), any());
		verify(streams, never()).completeActiveMessage(anyString(), any(), any());
	}

	private void guardrail(Function<String, GuardrailNounMetadata> verdict) {
		IGuardrailReactorFunctionEngine engine = mock(IGuardrailReactorFunctionEngine.class);
		when(engine.execute(any(NounStore.class), any())).thenAnswer(call -> {
			String text = String.valueOf(((NounStore) call.getArgument(0)).getNoun("prompt").get(0));
			checked.add(text);
			return verdict.apply(text);
		});
		utility.when(() -> Utility.getGuardrailEngine(GUARDRAIL)).thenReturn(engine);
	}

	private AgentHarnessResult run(JSONObject answer) throws Exception {
		return run(answer, GUARDRAIL);
	}

	/** Runs the harness against an agent that gives one answer to a message. */
	private AgentHarnessResult run(JSONObject answer, String guardrailId) throws Exception {
		if (server != null) {
			server.stop(0);
		}
		server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
		String address = "http://127.0.0.1:" + server.getAddress().getPort();
		server.createContext("/", exchange -> {
			String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
			sent.add(body);
			byte[] bytes = answer.toString().getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(200, bytes.length);
			exchange.getResponseBody().write(bytes);
			exchange.close();
		});
		server.start();

		Properties smss = new Properties();
		smss.setProperty(IProject.A2A_ENDPOINT, address);
		smss.setProperty(IProject.A2A_PROTOCOL, "jsonrpc_1.0");
		if (guardrailId != null) {
			smss.setProperty(IProject.A2A_GUARDRAIL, guardrailId);
		}
		IProject project = mock(IProject.class);
		when(project.getSmssProp()).thenReturn(smss);
		when(project.getExternalAgentSettings()).thenCallRealMethod();
		utility.when(() -> Utility.getProject("agent-1")).thenReturn(project);

		AgentConfig config = mock(AgentConfig.class);
		when(config.getWorkspaceId()).thenReturn("agent-1");
		when(config.getBudgets()).thenReturn(mock(AgentConfig.Budgets.class));
		Room room = mock(Room.class);
		when(room.getMessages()).thenReturn(new ArrayList<>());
		AgentRunContext ctx = mock(AgentRunContext.class);
		when(ctx.getAgentConfig()).thenReturn(config);
		when(ctx.getRoom()).thenReturn(room);
		when(ctx.getRunId()).thenReturn("run-1");
		when(ctx.getInput()).thenReturn("question");
		try (MockedStatic<AgentRunStreamService> service = mockStatic(AgentRunStreamService.class);
				MockedStatic<RoomMessageStore> store = mockStatic(RoomMessageStore.class);
				MockedStatic<AgentRunConversation> conversation = mockStatic(AgentRunConversation.class)) {
			service.when(AgentRunStreamService::get).thenReturn(streams);
			store.when(() -> RoomMessageStore.persist(any(), any())).thenReturn(true);
			conversation.when(() -> AgentRunConversation.addQuestion(any(), any(), any())).thenReturn("question-1");
			return new A2AAgentHarness().execute(ctx);
		}
	}

	private static JSONObject replying(String text) {
		return result(new JSONObject().put("message", message(text)));
	}

	private static JSONObject task(String state, String text) {
		return result(new JSONObject().put("task", new JSONObject().put("id", "t").put("contextId", "c").put("status",
				new JSONObject().put("state", state).put("message", message(text)))));
	}

	private static JSONObject error(String text) {
		return new JSONObject().put("jsonrpc", "2.0").put("error", new JSONObject().put("code", -32603).put("message", text));
	}

	private static JSONObject result(JSONObject result) {
		return new JSONObject().put("jsonrpc", "2.0").put("result", result);
	}

	private static JSONObject message(String text) {
		return new JSONObject().put("messageId", "m").put("role", "ROLE_AGENT").put("parts",
				List.of(Map.of("text", text)));
	}
}
