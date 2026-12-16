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
package prerna.remoteviewer.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import prerna.engine.api.ITypeSafeEngine;
import prerna.engine.impl.model.responses.TypeSafeModelEngineResponse;
import prerna.om.Insight;
import prerna.reactor.playwright.PlaywrightSession;
import prerna.remoteviewer.model.RemoteBrowserControlOwner;
import prerna.remoteviewer.model.RemoteBrowserInputEvent;
import prerna.remoteviewer.security.RemoteBrowserInputEventValidator;
import prerna.remoteviewer.service.RemoteBrowserFastSnapshot.ActionSpace;

class BrowserAgentUnitTest {

	@Test
	void buildActionSpaceGroupsOperationsByNodeAndSelectOptions() {
		List<Map<String, Object>> actions = List.of(
				Map.of("id", "e1", "node", 10, "kind", "fill", "role", "textbox", "label", "Search", "value", ""),
				Map.of("id", "e2", "node", 10, "kind", "click", "role", "textbox", "label", "Open Search", "value", ""),
				Map.of("id", "e3", "node", 11, "kind", "click", "role", "button", "label", "Submit", "value", ""),
				Map.of("id", "e4", "node", 12, "kind", "select", "role", "combobox", "label", "Cabin -> Economy",
						"value", "econ", "current_value", "Business"),
				Map.of("id", "e5", "node", 12, "kind", "select", "role", "combobox", "label", "Cabin -> First",
						"value", "first", "current_value", "Business"),
				Map.of("id", "scroll_down", "kind", "scroll", "label", "Scroll down", "delta", 560),
				Map.of("id", "wait", "kind", "wait", "label", "Wait"));

		ActionSpace space = RemoteBrowserFastSnapshot.buildActionSpace(actions);
		assertEquals(3, space.elements().size());
		assertEquals(Set.of("CLICK", "TYPE_TEXT", "SELECT"), space.targets().keySet());
		assertEquals(Set.of("1"), space.targets().get("TYPE_TEXT").keySet());
		assertEquals(Set.of("1", "2"), space.targets().get("CLICK").keySet());
		assertEquals(Set.of("3:1", "3:2"), space.targets().get("SELECT").keySet());
		assertEquals(Set.of("SCROLL_DOWN", "WAIT"), space.controls().keySet());

		Map<String, Object> snapshot = Map.of("actions", actions);
		assertEquals("e1", RemoteBrowserFastSnapshot.resolveActionByRef(snapshot, "type", "[1]").get("id"));
		assertEquals("e3", RemoteBrowserFastSnapshot.resolveActionByRef(snapshot, "click", "2").get("id"));
		assertEquals("e5", RemoteBrowserFastSnapshot.resolveActionByRef(snapshot, "select", "3:2").get("id"));
	}

	@Test
	void validateChoiceEnforcesStrictProbabilityContract() {
		Map<String, Object> valid = Map.of("choice", "CLICK", "confidence", 0.9, "probabilities",
				Map.of("CLICK", 0.9, "DONE", 0.1));
		assertEquals("CLICK", JevBrowserAgentService.validateChoice(valid, Set.of("CLICK", "DONE")).get("choice"));

		// Unknown choice key rejected
		Map<String, Object> badKey = Map.of("choice", "HACK", "confidence", 0.9, "probabilities",
				Map.of("CLICK", 0.9, "DONE", 0.1));
		assertThrows(IllegalArgumentException.class,
				() -> JevBrowserAgentService.validateChoice(badKey, Set.of("CLICK", "DONE")));

		// Non-max choice rejected
		Map<String, Object> nonMax = Map.of("choice", "DONE", "confidence", 0.1, "probabilities",
				Map.of("CLICK", 0.9, "DONE", 0.1));
		assertThrows(IllegalArgumentException.class,
				() -> JevBrowserAgentService.validateChoice(nonMax, Set.of("CLICK", "DONE")));

		// Sum != 1 rejected
		Map<String, Object> badSum = Map.of("choice", "CLICK", "confidence", 0.5, "probabilities",
				Map.of("CLICK", 0.5, "DONE", 0.1));
		assertThrows(IllegalArgumentException.class,
				() -> JevBrowserAgentService.validateChoice(badSum, Set.of("CLICK", "DONE")));
	}

	@Test
	void chooseWithJevUsesOnlySelectedOperationTargetHead() {
		List<Map<String, Object>> actions = List.of(
				Map.of("id", "e1", "node", 1, "kind", "fill", "role", "textbox", "label", "Origin", "value", ""),
				Map.of("id", "e2", "node", 2, "kind", "click", "role", "button", "label", "Search", "value", ""),
				Map.of("id", "wait", "kind", "wait", "label", "Wait"));
		Map<String, Object> page = new LinkedHashMap<>();
		page.put("url", "https://example.com");
		page.put("title", "Flights");
		page.put("text", "Book flights");
		page.put("hasPasswordField", false);
		page.put("actions", actions);

		ITypeSafeEngine mockJev = mock(ITypeSafeEngine.class);
		Insight mockInsight = mock(Insight.class);

		Map<String, Object> opProbs = new LinkedHashMap<>();
		opProbs.put("TYPE_TEXT", 0.05);
		opProbs.put("CLICK", 0.85);
		opProbs.put("WAIT", 0.02);
		opProbs.put("DONE", 0.03);
		opProbs.put("NEED_HUMAN", 0.03);
		opProbs.put("BLOCKED", 0.02);

		Map<String, Object> rawResp = Map.of("model", "jev-latest", "usage", Map.of("input_tokens", 120, "output_tokens", 8),
				"answers", Map.of(
						"operation", Map.of("type", "choice", "choice", "CLICK", "confidence", 0.85, "probabilities", opProbs),
						"click_target", Map.of("type", "choice", "choice", "2", "confidence", 0.99, "probabilities", Map.of("2", 1.0)),
						// Intentionally malformed unused head — must NOT fail when operation=CLICK
						"type_text_target", Map.of("type", "choice", "choice", "INVALID", "confidence", 0.0, "probabilities", Map.of())));

		when(mockJev.evaluate(any(), anyMap(), any(Insight.class), anyMap()))
				.thenReturn(TypeSafeModelEngineResponse.fromObject(rawResp));

		JevBrowserAgentService.Decision decision = JevBrowserAgentService.chooseWithJev(mockJev, page, "Click search",
				List.of(), mockInsight);
		assertEquals("CLICK", decision.operation());
		assertEquals("2", decision.target());
		assertNotNull(decision.action());
		assertEquals("e2", decision.action().get("id"));
	}

	@Test
	void chooseWithJevHandlesNeedHumanCleanly() {
		List<Map<String, Object>> actions = List.of(
				Map.of("id", "e1", "node", 1, "kind", "click", "role", "button", "label", "Sign in", "value", ""),
				Map.of("id", "wait", "kind", "wait", "label", "Wait"));
		Map<String, Object> page = Map.of("url", "https://example.com/login", "title", "Login", "text", "Enter password",
				"hasPasswordField", true, "actions", actions);

		ITypeSafeEngine mockJev = mock(ITypeSafeEngine.class);
		Insight mockInsight = mock(Insight.class);
		Map<String, Object> opProbs = Map.of("CLICK", 0.05, "WAIT", 0.02, "DONE", 0.01, "NEED_HUMAN", 0.90, "BLOCKED", 0.02);
		Map<String, Object> rawResp = Map.of("model", "jev-latest", "usage", Map.of("input_tokens", 90, "output_tokens", 4),
				"answers", Map.of("operation",
						Map.of("type", "choice", "choice", "NEED_HUMAN", "confidence", 0.90, "probabilities", opProbs)));

		when(mockJev.evaluate(any(), anyMap(), any(Insight.class), anyMap()))
				.thenReturn(TypeSafeModelEngineResponse.fromObject(rawResp));

		JevBrowserAgentService.Decision decision = JevBrowserAgentService.chooseWithJev(mockJev, page, "Log in",
				List.of(), mockInsight);
		assertEquals("NEED_HUMAN", decision.operation());
		assertNull(decision.action());
	}

	@Test
	void controlOwnershipTransitionsAndTakeoverEventsValidate() {
		PlaywrightSession ps = mock(PlaywrightSession.class);
		when(ps.getTabPages()).thenReturn(Map.of());
		RemoteBrowserSession session = new RemoteBrowserSession("sess-1", "u1", "NATIVE", ps, 1280, 720);

		assertEquals(RemoteBrowserControlOwner.IDLE, session.getControlOwner());
		session.setLastAgentStepSummary("#1 CLICK · old room step");
		session.beginAgentControl("Find flights");
		assertEquals(RemoteBrowserControlOwner.AGENT, session.getControlOwner());
		assertEquals("", session.getLastAgentStepSummary());
		assertFalse(session.isAgentPauseRequested());

		session.requestHumanTakeover("Solve 2FA");
		assertEquals(RemoteBrowserControlOwner.HUMAN, session.getControlOwner());
		assertTrue(session.isAgentPauseRequested());
		assertEquals("Solve 2FA", session.getTakeoverReason());

		session.handbackToAgent();
		assertEquals(RemoteBrowserControlOwner.IDLE, session.getControlOwner());
		assertFalse(session.isAgentPauseRequested());
		assertEquals("", session.getTakeoverReason());

		RemoteBrowserInputEvent takeoverEvt = new RemoteBrowserInputEvent();
		takeoverEvt.setType("takeover");
		RemoteBrowserInputEventValidator.validate(takeoverEvt, 1280, 720);

		RemoteBrowserInputEvent handbackEvt = new RemoteBrowserInputEvent();
		handbackEvt.setType("handback");
		RemoteBrowserInputEventValidator.validate(handbackEvt, 1280, 720);
	}

	@Test
	void detectLoopReasonCatchesRepeatedToggleAndOscillationButAllowsCalendarNext() {
		Map<String, Object> toggle = Map.of("operation", "CLICK", "target", "2", "action", "Select all airlines");
		assertNull(JevBrowserAgentService.detectLoopReason(List.of(toggle, toggle)));
		String repeatReason = JevBrowserAgentService.detectLoopReason(List.of(toggle, toggle, toggle));
		assertNotNull(repeatReason);
		assertTrue(repeatReason.contains("Select all airlines"));

		Map<String, Object> openDialog = Map.of("operation", "CLICK", "target", "22", "action", "Airlines");
		Map<String, Object> closeDialog = Map.of("operation", "CLICK", "target", "1", "action", "Close dialog");
		String oscReason = JevBrowserAgentService.detectLoopReason(
				List.of(openDialog, closeDialog, openDialog, closeDialog));
		assertNotNull(oscReason);
		assertTrue(oscReason.contains("Oscillation"));

		Map<String, Object> nextMonth = Map.of("operation", "CLICK", "target", "67", "action", "Next");
		assertNull(JevBrowserAgentService.detectLoopReason(List.of(nextMonth, nextMonth, nextMonth)));

		Map<String, Object> scrollDown = Map.of("operation", "SCROLL_DOWN", "target", "", "action", "Scroll down");
		assertNull(JevBrowserAgentService.detectLoopReason(List.of(scrollDown, scrollDown, scrollDown)));

		Map<String, Object> waitStep = Map.of("operation", "WAIT", "target", "", "action", "Wait for the page to update");
		assertNull(JevBrowserAgentService.detectLoopReason(List.of(waitStep, waitStep)));
		String waitReason = JevBrowserAgentService.detectLoopReason(List.of(waitStep, waitStep, waitStep));
		assertNotNull(waitReason);
		assertTrue(waitReason.contains("WAIT"));

		// Scroll ping-pong caught, while unidirectional scrolling remains allowed
		Map<String, Object> scrollUp = Map.of("operation", "SCROLL_UP", "target", "", "action", "Scroll up");
		String scrollPingPong = JevBrowserAgentService.detectLoopReason(
				List.of(scrollDown, scrollUp, scrollDown, scrollUp));
		assertNotNull(scrollPingPong);
		assertTrue(scrollPingPong.contains("scrolling"));

		// Calendar Next/Previous ping-pong caught, while one-way Next/Next/Next remains allowed
		Map<String, Object> prevMonth = Map.of("operation", "CLICK", "target", "110", "action", "Previous");
		String navPingPong = JevBrowserAgentService.detectLoopReason(
				List.of(nextMonth, nextMonth, prevMonth, prevMonth, nextMonth));
		assertNotNull(navPingPong);
		assertTrue(navPingPong.contains("Next and Previous"));
	}
}
