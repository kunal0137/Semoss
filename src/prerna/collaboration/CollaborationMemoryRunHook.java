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

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import prerna.auth.User;
import prerna.engine.impl.model.Room;
import prerna.reactor.agent.AgentHarnessResult;
import prerna.reactor.agent.AgentHarnessResult.ToolCallRecord;
import prerna.reactor.agent.AgentRunContext;
import prerna.reactor.agent.IAgentRunHook;

/**
 * Added by AgentConfigLoader to every root run in an assistant room: once the run finishes, it asks for a
 * review of the chat (BrainMemoryReview), captures passive workflow/tool-miss signals, triggers periodic
 * consolidation when due, and commits what the run changed in the owner's wiki.
 */
public final class CollaborationMemoryRunHook implements IAgentRunHook {

	private static final Set<String> SEARCH_TOOLS = Set.of("SearchMail", "ListChats", "SearchFiles", "ListEvents",
			"FindPerson");

	@Override
	public void afterRun(AgentRunContext ctx, AgentHarnessResult result) {
		if (result == null || result.getCompletionError() != null
				|| ctx.getSpawnDepth() != AgentRunContext.ROOT_SPAWN_DEPTH) {
			return;
		}
		Room room = ctx.getRoom();
		User user = ctx.getInsight() == null ? null : ctx.getInsight().getUser();
		if (user != null && CollaborationRunMode.of(room) != null) {
			// the agent writes the wiki from its sandbox, so what a run changed is committed here
			CollaborationWikiUtils.snapshot(user, "wiki: update from run in room " + room.getId());
		}
		if (user != null && CollaborationRunMode.isChat(room)) {
			observeRunSignals(user, room.getId(), result.getToolCallRecords());
			BrainMemoryReview.schedule(user, room.getId(), CollaborationUtils.threadIdOf(room));
			CollaborationConsolidation.maybeSchedule(user);
			if (CollaborationUtils.brainEnabled()) {
				BrainChatTopics.schedule(user, room.getId());
			}
		}
	}

	private static void observeRunSignals(User user, String roomId, List<ToolCallRecord> records) {
		if (records == null || records.isEmpty()) {
			return;
		}
		try {
			List<String> sequence = new ArrayList<>();
			String emptySearchTool = null;
			for (ToolCallRecord rec : records) {
				String name = rec.getToolName();
				if (name == null || name.isBlank()) {
					continue;
				}
				if (rec.isSuccess()) {
					sequence.add(name);
				}
				if (SEARCH_TOOLS.contains(name) && rec.isSuccess()) {
					boolean empty = looksEmptyResult(rec.getResult());
					if (empty && emptySearchTool == null) {
						emptySearchTool = name;
					} else if (!empty && emptySearchTool != null && !emptySearchTool.equals(name)) {
						CollaborationSignalUtils.recordToolRetryOrMiss(user, roomId, emptySearchTool, name, null);
						emptySearchTool = null;
					}
				}
			}
			if (sequence.size() >= 3) {
				CollaborationSignalUtils.recordWorkflowPattern(user, roomId, sequence, null);
			}
		} catch (RuntimeException ignored) {
			// Telemetry must never fail afterRun
		}
	}

	private static boolean looksEmptyResult(String result) {
		if (result == null || result.isBlank()) {
			return true;
		}
		String s = result.replaceAll("\\s+", "");
		return s.contains("\"items\":[]") || s.contains("\"chats\":[]") || s.contains("\"files\":[]")
				|| s.contains("\"events\":[]") || s.contains("\"total\":0");
	}
}
