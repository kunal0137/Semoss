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

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import prerna.auth.utils.SecurityEngineUtils;
import prerna.om.Insight;
import prerna.reactor.agent.exceptions.AgentCancelledException;
import prerna.sablecc2.om.NounStore;
import prerna.sablecc2.om.ReactorKeysEnum;
import prerna.sablecc2.om.nounmeta.GuardrailNounMetadata;
import prerna.sablecc2.om.nounmeta.NounMetadata;
import prerna.util.Constants;
import prerna.util.Utility;

/**
 * The guardrail an external agent's owner chose. It checks each message before
 * it is sent and each reply before anyone sees it. Text it refuses goes no
 * further, and neither does text it could not check, whatever verdict the
 * guardrail gives when its judge fails.
 */
public final class ExternalAgentGuardrail {

	private static final Logger classLogger = LogManager.getLogger(ExternalAgentGuardrail.class);

	private final String guardrailId;
	private final Insight insight;

	/**
	 * @param guardrailId the guardrail's engine id
	 * @param insight     the insight of the person the agent runs for
	 */
	public ExternalAgentGuardrail(String guardrailId, Insight insight) {
		this.guardrailId = guardrailId;
		this.insight = insight;
	}

	/** Stops a message the guardrail refuses or cannot check. */
	void requireMayBeSent(String text) {
		requirePass(text, "The message was not sent");
	}

	/** Stops text of the agent the guardrail refuses or cannot check. */
	void requireMayBeShown(String text) {
		requirePass(text, "The agent's reply is not shown");
	}

	/**
	 * Checks that the guardrail can run, with a short text whose verdict does not
	 * matter.
	 *
	 * @throws IllegalArgumentException when it cannot
	 */
	public void requireRuns() {
		if (check("Hello") == null) {
			throw new IllegalArgumentException("The guardrail " + name() + " could not run, so it was not saved");
		}
	}

	/** The reasons a guardrail gives can repeat the text, so they are left out. */
	private void requirePass(String text, String stopped) {
		Boolean pass = check(text);
		if (pass == null) {
			throw new IllegalStateException(
					stopped + ", because the guardrail " + name() + " could not run. Try again, or ask the agent's owner");
		}
		if (!pass) {
			throw new IllegalStateException(stopped + ", because the guardrail " + name() + " blocked it");
		}
	}

	/** Whether the text passes, or null when the guardrail could not check it. */
	private Boolean check(String text) {
		NounStore input = new NounStore("guardrailInput");
		input.makeGenRowStruct(ReactorKeysEnum.PROMPT.getKey()).add(NounMetadata.predictNounMetadata(text));
		if (insight != null) {
			input.makeGenRowStruct(Constants.INSIGHT).add(NounMetadata.predictNounMetadata(insight));
		}
		GuardrailNounMetadata verdict;
		try {
			verdict = Utility.getGuardrailEngine(guardrailId).execute(input, null);
		} catch (Exception e) {
			if (Thread.currentThread().isInterrupted()) {
				throw new AgentCancelledException();
			}
			classLogger.warn("Guardrail {} of an external agent could not run", guardrailId, e);
			return null;
		}
		if (Thread.currentThread().isInterrupted()) {
			throw new AgentCancelledException();
		}
		return verdict == null || verdict.couldNotEvaluate() ? null : verdict.isPass();
	}

	private String name() {
		String name = SecurityEngineUtils.getEngineAliasForId(guardrailId);
		return name == null ? guardrailId : name;
	}
}
