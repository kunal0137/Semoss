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
package prerna.reactor.browser;

import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import prerna.auth.User;
import prerna.auth.utils.SecurityEngineUtils;
import prerna.engine.api.IEngine;
import prerna.engine.api.IModelEngine;
import prerna.engine.api.ITypeSafeEngine;
import prerna.engine.api.ModelTypeEnum;
import prerna.engine.impl.model.Room;
import prerna.engine.impl.model.RoomUtils;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.remoteviewer.service.JevBrowserAgentService;
import prerna.remoteviewer.service.RemoteBrowserSession;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.nounmeta.NounMetadata;
import prerna.util.Utility;

/**
 * Runs an autonomous multi-step browser goal using the ultrafast Jev System-1
 * decision loop ({@link JevBrowserAgentService}), with live sidebar streaming,
 * instant human takeover support, and automatic fallback to a fast chat model
 * when no {@code TYPESAFE} engine is configured.
 */
public class BrowserRunTaskReactor extends AbstractReactor {

	private static final Logger classLogger = LogManager.getLogger(BrowserRunTaskReactor.class);

	private static final String KEY_GOAL = "goal";
	private static final String KEY_URL = "url";
	private static final String KEY_MAX_STEPS = "max_steps";
	private static final String KEY_JEV_ENGINE = "jev_engine";
	private static final String KEY_TEXT_ENGINE = "text_engine";
	private static final String KEY_SESSION_ID = "session_id";

	private static final String PROP_JEV_ENGINE_ID = "BROWSER_AGENT_JEV_ENGINE_ID";
	private static final String PROP_TEXT_ENGINE_ID = "BROWSER_AGENT_TEXT_ENGINE_ID";

	public BrowserRunTaskReactor() {
		this.keysToGet = new String[] { KEY_GOAL, KEY_URL, KEY_MAX_STEPS, KEY_JEV_ENGINE, KEY_TEXT_ENGINE,
				KEY_SESSION_ID };
		this.keyRequired = new int[] { 1, 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		organizeKeys();
		User user = BrowserReactorSupport.requireUser(this.insight);
		String goal = BrowserReactorSupport.clean(this.keyValue.get(KEY_GOAL));
		if (goal.isEmpty()) {
			throw new IllegalArgumentException("goal is required for browser_run_task");
		}
		String url = BrowserReactorSupport.clean(this.keyValue.get(KEY_URL));
		int maxSteps = BrowserReactorSupport.parseBoundedInt(this.keyValue.get(KEY_MAX_STEPS),
				JevBrowserAgentService.DEFAULT_MAX_STEPS, 1, JevBrowserAgentService.MAX_STEPS_CAP);
		String requestedJev = BrowserReactorSupport.clean(this.keyValue.get(KEY_JEV_ENGINE));
		String requestedText = BrowserReactorSupport.clean(this.keyValue.get(KEY_TEXT_ENGINE));
		String sessionId = BrowserReactorSupport.clean(this.keyValue.get(KEY_SESSION_ID));

		ITypeSafeEngine jevEngine = resolveJevEngine(user, requestedJev);
		IModelEngine textEngine = resolveTextEngine(user, requestedText);
		if (jevEngine == null && textEngine == null) {
			throw new IllegalStateException(
					"No TYPESAFE/Jev engine or accessible chat model is configured for browser_run_task.");
		}

		RemoteBrowserSession session = BrowserReactorSupport.openOrReuseSession(this.insight, sessionId, url);
		Map<String, Object> result = JevBrowserAgentService.runTask(session, goal, maxSteps, jevEngine, textEngine,
				this.insight);
		return new NounMetadata(result, PixelDataType.MAP);
	}

	private ITypeSafeEngine resolveJevEngine(User user, String explicitId) {
		String configured = firstNonBlank(explicitId, configValue(PROP_JEV_ENGINE_ID));
		if (!configured.isEmpty()) {
			if (!SecurityEngineUtils.userCanViewEngine(user, configured)) {
				throw new SecurityException("Jev engine '" + configured + "' does not exist or user lacks access");
			}
			IModelEngine model = Utility.getModel(configured);
			if (model instanceof ITypeSafeEngine ts) {
				return ts;
			}
			throw new IllegalArgumentException("Engine '" + configured + "' is not a TYPESAFE/Jev model engine");
		}

		// Auto-discover the first accessible TYPESAFE model engine for this user
		try {
			List<Map<String, Object>> models = SecurityEngineUtils.getUserEngineList(user,
					List.of(IEngine.CATALOG_TYPE.MODEL.toString()), 50, 0);
			if (models != null) {
				for (Map<String, Object> row : models) {
					String subType = firstNonBlank(stringVal(row.get("app_subtype")),
							stringVal(row.get("database_subtype")), stringVal(row.get("engine_subtype")));
					if (ModelTypeEnum.TYPESAFE.getModelName().equalsIgnoreCase(subType)) {
						String id = firstNonBlank(stringVal(row.get("app_id")), stringVal(row.get("engine_id")),
								stringVal(row.get("database_id")));
						if (!id.isEmpty()) {
							IModelEngine candidate = Utility.getModel(id);
							if (candidate instanceof ITypeSafeEngine ts) {
								classLogger.info("Auto-discovered TYPESAFE engine {} for browser_run_task", id);
								return ts;
							}
						}
					}
				}
			}
		} catch (Exception e) {
			classLogger.debug("Could not auto-discover TYPESAFE engine: {}", e.getMessage());
		}
		return null;
	}

	private IModelEngine resolveTextEngine(User user, String explicitId) {
		String roomModelId = "";
		try {
			Room room = RoomUtils.getCachedRoomWithoutRefresh(this.insight.getInsightId(), this.insight);
			if (room != null) {
				Object optModel = room.getOptionsMap() == null ? null : room.getOptionsMap().get("modelId");
				roomModelId = firstNonBlank(stringVal(optModel), stringVal(room.getModelId()));
			}
		} catch (Exception ignored) {
		}
		String engineId = firstNonBlank(explicitId, configValue(PROP_TEXT_ENGINE_ID), roomModelId);
		if (engineId.isEmpty()) {
			return null;
		}
		if (!SecurityEngineUtils.userCanViewEngine(user, engineId)) {
			throw new SecurityException("Text model engine '" + engineId + "' does not exist or user lacks access");
		}
		IModelEngine model = Utility.getModel(engineId);
		if (model instanceof ITypeSafeEngine) {
			return null;
		}
		return model;
	}

	private static String configValue(String key) {
		String prop = Utility.getDIHelperProperty(key);
		if (prop != null && !prop.isBlank()) {
			return prop.trim();
		}
		String env = System.getenv(key);
		return env == null ? "" : env.trim();
	}

	private static String stringVal(Object value) {
		return value == null ? "" : String.valueOf(value).trim();
	}

	private static String firstNonBlank(String... values) {
		for (String v : values) {
			if (v != null && !v.isBlank()) {
				return v.trim();
			}
		}
		return "";
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Runs an autonomous multi-step browser goal using a fast Jev System-1 decision loop (with chat-model fallback), pausing cleanly for human takeover on login/2FA/CAPTCHA or user click.")
				.key(KEY_GOAL, "Natural-language task goal and visible completion condition.")
				.key(KEY_URL, "Optional start URL; omit to continue on the currently open browser page.")
				.key(KEY_MAX_STEPS, "Maximum browser actions (1..60). Defaults to 25.")
				.key(KEY_JEV_ENGINE, "Optional TYPESAFE/Jev model engine ID.")
				.key(KEY_TEXT_ENGINE, "Optional fast chat model engine ID for TYPE_TEXT values or fallback decisions.")
				.key(KEY_SESSION_ID, "Optional remote browser session ID.");
	}
}
