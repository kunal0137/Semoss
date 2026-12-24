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

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.apache.commons.lang3.StringUtils;
import org.json.JSONArray;
import org.json.JSONObject;

import prerna.project.impl.ProjectExternalAgent.Protocol;
import prerna.util.ValueUtils;

/**
 * What an external agent says about itself in its A2A agent card, and where its
 * messages go.
 *
 * @param name        the agent's name
 * @param description what it does, or null
 * @param version     its own version, or null
 * @param provider    who runs it, or null
 * @param skills      the names of its skills
 * @param url         where its messages go
 * @param protocol    what it speaks there
 * @param tenant      the tenant to name in each call, or null
 * @param streaming   whether it can send its reply as it writes it
 */
public record A2AAgentCard(String name, String description, String version, String provider, List<String> skills,
		URI url, Protocol protocol, String tenant, boolean streaming) {

	/** The transport of a card before 1.0 that names none. */
	private static final String DEFAULT_TRANSPORT = "JSONRPC";
	/** The most skills kept from a card. */
	private static final int MAX_SKILLS = 50;
	/** The most characters kept from each text of a card. */
	private static final int MAX_TEXT_CHARS = 2000;

	/** One way a card offers to call the agent; protocol is null for one not spoken here. */
	private record Offer(String url, String version, String binding, String tenant, Protocol protocol) {
	}

	/**
	 * An agent whose card is not read, called at the address a person entered. It is
	 * asked for its reply instead of sent a stream, since nothing says it can stream.
	 *
	 * @param url      where its messages go
	 * @param protocol what it speaks there
	 */
	static A2AAgentCard direct(URI url, Protocol protocol) {
		return new A2AAgentCard("", null, null, null, List.of(), url, protocol, null, false);
	}

	/**
	 * Reads a card of A2A 1.0 or 0.3. When it offers several ways to call the agent,
	 * the first of {@link Protocol} is taken: 1.0 before 0.3, and JSON-RPC before
	 * HTTP+JSON.
	 *
	 * @param card    the card's JSON
	 * @param cardUrl where the card was read, which a relative url is under
	 * @return the card
	 * @throws A2AException when it is not a card, or offers nothing spoken here
	 */
	static A2AAgentCard parse(JSONObject card, URI cardUrl) {
		List<Offer> offers = offers(card);
		Offer target = null;
		for (Offer offer : offers) {
			if (offer.protocol() != null && (target == null || offer.protocol().compareTo(target.protocol()) < 0)) {
				target = offer;
			}
		}
		if (target == null) {
			throw new A2AException(unsupportedReason(offers));
		}
		URI url;
		try {
			url = cardUrl.resolve(target.url());
		} catch (IllegalArgumentException e) {
			throw new A2AException("The agent's card holds an address that is not a valid url", e);
		}
		JSONObject capabilities = card.optJSONObject("capabilities");
		JSONObject provider = card.optJSONObject("provider");
		String name = text(card, "name");
		return new A2AAgentCard(name == null ? "External agent" : name, text(card, "description"),
				text(card, "version"), provider == null ? null : text(provider, "organization"), skillNames(card), url,
				target.protocol(), target.tenant(), capabilities != null && capabilities.optBoolean("streaming", false));
	}

	/**
	 * The ways a card offers to call the agent. 1.0 lists them; 0.3 has a main url
	 * with its transport, and more beside it. A card can have both, for callers of
	 * either version.
	 */
	private static List<Offer> offers(JSONObject card) {
		List<Offer> offers = new ArrayList<>();
		for (JSONObject offer : objects(card, "supportedInterfaces")) {
			addOffer(offers, offer, text(offer, "protocolVersion"), text(offer, "protocolBinding"));
		}
		String version = text(card, "protocolVersion");
		String transport = text(card, "preferredTransport");
		addOffer(offers, card, version, transport == null ? DEFAULT_TRANSPORT : transport);
		for (JSONObject offer : objects(card, "additionalInterfaces")) {
			addOffer(offers, offer, version, text(offer, "transport"));
		}
		return offers;
	}

	private static void addOffer(List<Offer> offers, JSONObject holder, String version, String binding) {
		String url = text(holder, "url");
		if (url != null) {
			Protocol protocol = version == null || binding == null ? null : Protocol.of(version, binding);
			offers.add(new Offer(url, version, binding, text(holder, "tenant"), protocol));
		}
	}

	private static List<JSONObject> objects(JSONObject card, String key) {
		List<JSONObject> objects = new ArrayList<>();
		JSONArray array = card.optJSONArray(key);
		for (int i = 0; array != null && i < array.length(); i++) {
			if (array.optJSONObject(i) != null) {
				objects.add(array.getJSONObject(i));
			}
		}
		return objects;
	}

	/** Why a card cannot be used, for the person connecting the agent. */
	private static String unsupportedReason(List<Offer> offers) {
		if (offers.isEmpty()) {
			return "This is not the card of an A2A agent";
		}
		if (offers.stream().allMatch(offer -> offer.version() == null)) {
			return "The agent's card does not say which A2A version it uses. Enter the address its messages go to, "
					+ "and choose the version and transport";
		}
		Set<String> offered = new LinkedHashSet<>();
		for (Offer offer : offers) {
			offered.add(StringUtils.abbreviate("A2A " + (offer.version() == null ? "?" : offer.version()) + " over "
					+ (offer.binding() == null ? "?" : offer.binding()), 60));
		}
		return "This agent takes " + String.join(", ", offered)
				+ ". Only A2A 1.0 and 0.3 over JSON-RPC or HTTP+JSON can be connected";
	}

	private static List<String> skillNames(JSONObject card) {
		List<String> names = new ArrayList<>();
		for (JSONObject skill : objects(card, "skills")) {
			String name = text(skill, "name");
			if (name != null && names.size() < MAX_SKILLS) {
				names.add(name);
			}
		}
		return List.copyOf(names);
	}

	/** A text of the card, trimmed and cut to a length to keep, or null. */
	private static String text(JSONObject json, String key) {
		Object value = json.opt(key);
		String text = value instanceof String string ? ValueUtils.trimToNull(string) : null;
		return text == null ? null : StringUtils.abbreviate(text, MAX_TEXT_CHARS);
	}
}
