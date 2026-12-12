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
package prerna.collaboration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.javatuples.Pair;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import prerna.auth.AccessToken;
import prerna.auth.AuthProvider;
import prerna.auth.User;
import prerna.collaboration.CollaborationEntityUtils.Entity;
import prerna.collaboration.CollaborationPlaybookUtils.PlaybookRule;
import prerna.engine.api.IModelEngine;
import prerna.engine.api.IRDBMSEngine;
import prerna.engine.impl.model.Room;
import prerna.engine.impl.model.message.AbstractMessage;
import prerna.engine.impl.model.message.InputMessage;
import prerna.engine.impl.model.message.ResponseMessage;
import prerna.engine.impl.model.responses.AskStringModelEngineResponse;
import prerna.util.AssetUtility;
import prerna.util.SystemEngineRegistry;
import prerna.util.Utility;
import prerna.util.sql.AbstractSqlQueryUtil;
import prerna.util.sql.RdbmsTypeEnum;
import prerna.util.sql.SqlQueryUtilFactory;

/**
 * Live end-to-end SEMOSS Java onboarding + self-learning integration test using
 * {@code inkling-2-small} on Ollama Cloud as the real {@link IModelEngine}.
 *
 * Run on-demand with {@code -Dcollab.live.ollama=true}. Skipped in normal offline CI builds.
 */
@EnabledIfSystemProperty(named = "collab.live.ollama", matches = "true")
class CollaborationLiveInklingIntegrationTests {

	private static final String MODEL_URL = System.getProperty("collab.live.url", "https://ollama.com/v1/chat/completions");
	private static final String MODEL_NAME = System.getProperty("collab.live.model", "inkling-2-small");
	private static final Gson GSON = new Gson();

	@Test
	void fullSemossOnboardingAndSelfLearningWithLiveInkling2Small() throws Exception {
		String apiKey = resolveApiKey();
		assertFalse(apiKey.isBlank(), "OLLAMA_API_KEY not found in env or ~/.hermes/.env");

		Connection conn = DriverManager.getConnection("jdbc:h2:mem:collab_live_" + UUID.randomUUID());
		AbstractSqlQueryUtil queryUtil = SqlQueryUtilFactory.initialize(RdbmsTypeEnum.H2_DB);
		IRDBMSEngine db = mock(IRDBMSEngine.class);
		when(db.getConnection()).thenReturn(conn);
		when(db.getQueryUtil()).thenReturn(queryUtil);
		when(db.getPreparedStatement(anyString())).thenAnswer(c -> conn.prepareStatement(c.getArgument(0)));

		Path tempAssets = Files.createTempDirectory("collab-live-onboarding-");
		IModelEngine liveInkling = buildOllamaModelEngine(MODEL_URL, MODEL_NAME, apiKey);

		try (MockedStatic<SystemEngineRegistry> registry = mockStatic(SystemEngineRegistry.class);
				MockedStatic<AssetUtility> assetUtil = mockStatic(AssetUtility.class);
				MockedStatic<BrainTopicModel> topicModel = mockStatic(BrainTopicModel.class);
				MockedStatic<Utility> util = mockStatic(Utility.class, Mockito.CALLS_REAL_METHODS)) {

			registry.when(SystemEngineRegistry::getCollaborationDb).thenReturn(db);
			assetUtil.when(() -> AssetUtility.getUserAssetFolder(anyString(), anyString()))
					.thenReturn(tempAssets.toString());
			topicModel.when(() -> BrainTopicModel.engine(any())).thenReturn("ollama-inkling-2-small");
			util.when(() -> Utility.getModel("ollama-inkling-2-small")).thenReturn(liveInkling);

			// 1. Create real SEMOSS Collaboration DB schema
			CollaborationOwlCreator creator = new CollaborationOwlCreator(queryUtil);
			try (Statement stmt = conn.createStatement()) {
				for (Pair<String, List<Pair<String, String>>> table : creator.getDBSchema()) {
					StringBuilder ddl = new StringBuilder("CREATE TABLE ").append(table.getValue0()).append(" (");
					List<Pair<String, String>> cols = table.getValue1();
					for (int i = 0; i < cols.size(); i++) {
						if (i > 0) {
							ddl.append(", ");
						}
						String colName = cols.get(i).getValue0();
						ddl.append(queryUtil.isSelectorKeyword(colName) ? queryUtil.getEscapeKeyword(colName) : colName)
								.append(' ').append(cols.get(i).getValue1());
					}
					ddl.append(')');
					stmt.execute(ddl.toString());
				}
			}

			// 2. Load real longacre world profile for SEMOSS live-mode onboarding
			Path worldJson = Path.of("/home/ubuntu/semoss/collab-fixture/worlds/longacre/world.json");
			String ownerName = "Marcus Halvorsen";
			String ownerEmail = "marcus@longacre.example";
			String ownerRole = "Enterprise Account Executive";
			StringBuilder workContext = new StringBuilder();
			List<Pair<String, Pair<String, String>>> vips = new ArrayList<>();
			if (Files.isRegularFile(worldJson)) {
				JsonObject world = JsonParser.parseString(Files.readString(worldJson, StandardCharsets.UTF_8))
						.getAsJsonObject();
				JsonObject ownerObj = world.getAsJsonObject("owner");
				ownerName = ownerObj.get("name").getAsString();
				ownerEmail = ownerObj.get("address").getAsString();
				ownerRole = ownerObj.get("about").getAsString().split("\\.")[0];
				JsonObject topics = world.getAsJsonObject("topics");
				int count = 0;
				for (String slug : topics.keySet()) {
					if (count++ >= 5) {
						break;
					}
					JsonObject t = topics.getAsJsonObject(slug);
					workContext.append(t.get("title").getAsString()).append(": ")
							.append(t.get("about").getAsString()).append('\n');
				}
				JsonObject people = world.getAsJsonObject("people");
				int vipCount = 0;
				for (String pid : people.keySet()) {
					if ("me".equals(pid) || vipCount >= 3) {
						continue;
					}
					JsonObject p = people.getAsJsonObject(pid);
					vips.add(Pair.with(p.get("name").getAsString(),
							Pair.with(p.get("address").getAsString(), p.get("role").getAsString())));
					vipCount++;
				}
			}

			AccessToken token = new AccessToken();
			token.setId("u-live-longacre");
			token.setProvider(AuthProvider.NATIVE);
			token.setName(ownerName);
			token.setEmail(ownerEmail);
			User user = spy(new User());
			user.setAccessToken(token);
			doReturn("asset-live-longacre").when(user).getAssetProjectId(any());
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			String ownerId = owner.getValue0();
			String ownerType = owner.getValue1();

			// 3. Execute REAL SEMOSS live-mode onboarding calls (BrainSaveProfile -> BrainFinishSetup)
			BrainProfileUtils.saveProfile(user, Map.of(
					"name", ownerName,
					"email", ownerEmail,
					"role", Map.of("value", ownerRole),
					"timezone", "America/Chicago",
					"workingHours", "9:00 AM - 5:30 PM",
					"workContext", workContext.toString()));
			int idx = 0;
			for (Pair<String, Pair<String, String>> vip : vips) {
				CollaborationDbUtils.update(
						"INSERT INTO BRAIN_PERSON (OWNER_ID, OWNER_TYPE, PERSON_ID, EMAIL_NORM, DISPLAY_NAME, JOB_TITLE, IS_VIP) "
								+ "VALUES (?, ?, ?, ?, ?, ?, ?)",
						ownerId, ownerType, "vip-" + (++idx), vip.getValue1().getValue0().toLowerCase(),
						vip.getValue0(), vip.getValue1().getValue1(), true);
			}

			Map<String, Object> setupStatus = BrainConnection.finishSetup(user);
			assertEquals(Boolean.TRUE, setupStatus.get("setupDone"));
			assertTrue(CollaborationWikiUtils.exists(user), "finishSetup must initialize wiki");
			String wikiPrompt = CollaborationWikiUtils.promptBlock(user);
			assertTrue(wikiPrompt.contains("# " + ownerName.split("\\s+")[0] + "'s notes"));
			String schemaMd = Files.readString(tempAssets.resolve("llm-wiki").resolve("schema.md"),
					StandardCharsets.UTF_8);
			assertTrue(schemaMd.contains("## Custom Templates"));
			assertTrue(schemaMd.contains("Fallback: `note`"));

			List<Entity> seededEntities = CollaborationEntityUtils.load(ownerId, ownerType,
					Set.of(CollaborationEntityUtils.ACTIVE));
			assertTrue(seededEntities.size() >= 5, "finishSetup must seed WORK_CONTEXT + VIP entities");

			// 4. Run REAL Java BrainMemoryReview.review(...) against LIVE inkling-2-small
			Room chatRoom = mock(Room.class);
			when(chatRoom.getId()).thenReturn("room-live-1");
			when(chatRoom.getProjectId()).thenReturn(CollaborationUtils.COLLABORATION_PROJECT_ID);
			when(chatRoom.getOptionsMap()).thenReturn(Map.of());
			InputMessage userTurn = InputMessage.text(chatRoom,
					"From now on, always check Teams before Outlook when I ask about deal desk approvals, and keep internal summaries under 3 bullets.");
			userTurn.setMessageId("m-live-1");
			ResponseMessage assistantTurn = ResponseMessage.builder()
					.withText("Got it -- I will check Teams first for deal desk approvals and keep summaries under 3 bullets.")
					.build();
			assistantTurn.setMessageId("m-live-2");
			List<AbstractMessage> roomMsgs = List.of(userTurn, assistantTurn);
			when(chatRoom.getMessages()).thenReturn(roomMsgs);
			user.getRoomHash().put("room-live-1", chatRoom);

			List<BrainMemoryUtils.Memory> learnedMemories = BrainMemoryReview.review(user, ownerId, ownerType,
					"room-live-1", null);
			List<PlaybookRule> rulesAfterReview = CollaborationPlaybookUtils.load(ownerId, ownerType,
					Set.of(CollaborationPlaybookUtils.ACTIVE, CollaborationPlaybookUtils.CANDIDATE));
			assertTrue(!learnedMemories.isEmpty() || !rulesAfterReview.isEmpty(),
					"Live inkling-2-small BrainMemoryReview.review must extract >=1 memory or playbook rule");

			// 5. Record 3 real draft-vs-sent deltas + 2 tool misses + 5 near-duplicate memories -> run REAL CollaborationConsolidation
			for (int i = 1; i <= 3; i++) {
				CollaborationSignalUtils.snapshotComposedDraft(user, "room-draft-" + i, "mail-" + i,
						"se@longacre.example", "", "Security review " + i,
						"Hi team,\n\nHope you are having a great week! I wanted to reach out and follow up on the security review questionnaire to see where things stand before Friday.\n\nBest regards,\n"
								+ ownerName);
				CollaborationSignalUtils.recordDraftSentDelta(user, "room-draft-" + i, "mail-" + i,
						"se@longacre.example", "", "Security review " + i,
						"Quick check -- where are we on the security questionnaire before Friday?\n\n- "
								+ ownerName.split("\\s+")[0]);
			}
			CollaborationSignalUtils.recordToolRetryOrMiss(user, "room-miss-1", "FindPerson", "ListChats",
					"find deal desk lead");
			CollaborationSignalUtils.recordToolRetryOrMiss(user, "room-miss-2", "FindPerson", "ListChats",
					"find renewal owner");

			for (int i = 1; i <= 5; i++) {
				BrainMemoryUtils.saveMemory(user, Map.of(
						"kind", "preference",
						"text", "Keep internal deal updates concise and direct (variant " + i + ").",
						"origin", BrainMemoryUtils.ASSISTANT));
			}

			Map<String, Object> report = CollaborationConsolidation.runNow(user);
			List<Map<String, Object>> draftingGuidance = CollaborationPlaybookUtils.draftingGuidance(user);
			List<PlaybookRule> allActiveRules = CollaborationPlaybookUtils.load(ownerId, ownerType,
					Set.of(CollaborationPlaybookUtils.ACTIVE));

			System.out.println("=== LIVE SEMOSS ONBOARDING + CONSOLIDATION REPORT (" + MODEL_NAME + ") ===");
			System.out.println("Owner: " + ownerName + " (" + ownerRole + ")");
			System.out.println("Wiki initialized: " + tempAssets.resolve("llm-wiki").resolve("index.md"));
			System.out.println("Seeded entities: " + seededEntities.size());
			System.out.println("BrainMemoryReview learned: memories=" + learnedMemories.size() + ", rulesAfterReview="
					+ rulesAfterReview.size());
			System.out.println("Consolidation report: " + report);
			System.out.println("GetWritingStyle learnedDraftingRules: " + draftingGuidance);
			System.out.println("Active playbook rules: " + allActiveRules);

			assertTrue((int) report.get("draftRules") >= 1, "Live inkling-2-small must distill >=1 drafting rule");
			assertEquals(1, report.get("routingRules"), "2-hit tool miss must promote 1 routing rule");
			assertFalse(draftingGuidance.isEmpty(),
					"GetWritingStyle draftingGuidance must expose distilled drafting rules");

			// Verify routine read-only split on live state
			Room routineRoom = mock(Room.class);
			when(routineRoom.getId()).thenReturn("routine-live");
			when(routineRoom.getOptionsMap()).thenReturn(Map.of(CollaborationUtils.ROOM_OPTION_ROUTINE, true));
			String routinePlaybook = CollaborationPlaybookUtils.promptBlock(user, routineRoom, Set.of());
			assertNotNull(routinePlaybook);
			assertTrue(routinePlaybook.contains("ListChats"));
			assertTrue(CollaborationEntityUtils.promptBlock(user, routineRoom, Set.of())
					.contains(seededEntities.get(0).canonicalName()));
		} finally {
			conn.close();
			try (var walk = Files.walk(tempAssets)) {
				walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
			}
		}
	}

	private static IModelEngine buildOllamaModelEngine(String url, String modelName, String apiKey) {
		HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
		IModelEngine engine = mock(IModelEngine.class);
		when(engine.ask(anyString(), any(), any(), anyMap())).thenAnswer(inv -> {
			String question = inv.getArgument(0);
			String contextArg = inv.getArgument(1);
			Map<String, Object> params = inv.getArgument(3);
			String sys = contextArg != null && !contextArg.isBlank() ? contextArg
					: (params != null && params.get("context") != null ? String.valueOf(params.get("context")) : "");

			JsonObject payload = new JsonObject();
			payload.addProperty("model", modelName);
			payload.addProperty("temperature", 0);
			JsonArray messages = new JsonArray();
			if (!sys.isBlank()) {
				JsonObject sm = new JsonObject();
				sm.addProperty("role", "system");
				sm.addProperty("content", sys);
				messages.add(sm);
			}
			JsonObject um = new JsonObject();
			um.addProperty("role", "user");
			um.addProperty("content", question);
			messages.add(um);
			payload.add("messages", messages);

			HttpRequest req = HttpRequest.newBuilder()
					.uri(URI.create(url))
					.timeout(Duration.ofSeconds(120))
					.header("Content-Type", "application/json")
					.header("Authorization", "Bearer " + apiKey)
					.header("User-Agent", "semoss-live-test/1.0")
					.POST(HttpRequest.BodyPublishers.ofString(GSON.toJson(payload), StandardCharsets.UTF_8))
					.build();
			HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
				throw new IllegalStateException("Ollama HTTP " + resp.statusCode() + ": " + resp.body());
			}
			JsonObject parsed = JsonParser.parseString(resp.body()).getAsJsonObject();
			String content = parsed.getAsJsonArray("choices").get(0).getAsJsonObject()
					.getAsJsonObject("message").get("content").getAsString();
			return new AskStringModelEngineResponse(content, 0, 0);
		});
		return engine;
	}

	private static String resolveApiKey() throws Exception {
		String env = System.getenv("OLLAMA_API_KEY");
		if (env != null && !env.isBlank()) {
			return env.trim();
		}
		Path envFile = Path.of("/home/ubuntu/.hermes/.env");
		if (Files.isRegularFile(envFile)) {
			for (String line : Files.readAllLines(envFile, StandardCharsets.UTF_8)) {
				String s = line.trim();
				if (s.startsWith("OLLAMA_API_KEY=")) {
					return s.substring("OLLAMA_API_KEY=".length()).trim().replaceAll("^[\"']|[\"']$", "");
				}
			}
		}
		return "";
	}
}
