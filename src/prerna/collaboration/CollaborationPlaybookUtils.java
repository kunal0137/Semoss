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

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.javatuples.Pair;

import prerna.auth.User;
import prerna.engine.impl.model.Room;

/**
 * Tier-2 Agent Dynamics / Playbook ({@code COLLAB_PLAYBOOK}): bounded behavioral rules
 * that guide how the assistant routes tools, disambiguates entities, formats responses,
 * drafts emails, and respects owner guardrails. Separated cleanly from declarative facts
 * ({@code BRAIN_MEMORY}) with a hard active cap ({@value #MAX_ACTIVE_RULES}) and a
 * 2-hit distinct-room promotion gate for implicit signals.
 */
public final class CollaborationPlaybookUtils {

	private static final Logger classLogger = LogManager.getLogger(CollaborationPlaybookUtils.class);

	// CATEGORY
	public static final String ROUTING = "routing";
	public static final String DISAMBIGUATION = "disambiguation";
	public static final String INTERACTION = "interaction";
	public static final String DRAFTING = "drafting";
	public static final String GUARDRAIL = "guardrail";
	public static final Set<String> CATEGORIES = Set.of(ROUTING, DISAMBIGUATION, INTERACTION, DRAFTING, GUARDRAIL);
	private static final List<String> CATEGORY_ORDER = List.of(GUARDRAIL, ROUTING, DISAMBIGUATION, INTERACTION,
			DRAFTING);

	// STATE
	public static final String CANDIDATE = "candidate";
	public static final String ACTIVE = "active";
	public static final String SUPERSEDED = "superseded";
	public static final String DISMISSED = "dismissed";
	public static final Set<String> STATES = Set.of(CANDIDATE, ACTIVE, SUPERSEDED, DISMISSED);

	// ORIGIN
	public static final String OWNER = "owner";
	public static final String CHAT_STEERING = "chat_steering";
	public static final String DRAFT_DELTA = "draft_delta";
	public static final String TOOL_TELEMETRY = "tool_telemetry";
	public static final String CONSOLIDATION = "consolidation";

	// ACTIONS for resolveRule
	public static final String CONFIRM = "confirm";
	public static final String PROMOTE = "promote";
	public static final String DISMISS = "dismiss";
	public static final String RESTORE = "restore";
	public static final Set<String> ACTIONS = Set.of(CONFIRM, PROMOTE, DISMISS, RESTORE);

	public static final int MAX_ACTIVE_RULES = 20;
	public static final int MAX_RULE_CHARS = 240;
	public static final int MAX_PROMPT_CHARS = 1500;
	public static final int DEFAULT_PROMOTE_ROOMS = 2;
	public static final int DRAFT_DELTA_PROMOTE_ROOMS = 3;

	private static final String LOCK = "playbook";
	private static final String OWNED = " WHERE OWNER_ID = ? AND OWNER_TYPE = ?";
	private static final String COLUMNS = "RULE_ID, CATEGORY, RULE_TEXT, SCOPE_ENTITY_ID, STATE, ORIGIN, CONFIRMED, "
			+ "EVIDENCE_COUNT, DISTINCT_ROOMS, ROOM_IDS_JSON, USE_COUNT, CONTRADICTION_COUNT, SOURCE_REF, REPLACES_ID, "
			+ "LAST_HIT_AT, CREATED_AT, UPDATED_AT, CONFIRMED_AT";
	private static final int COLUMN_COUNT = 18;

	private CollaborationPlaybookUtils() {
	}

	public record PlaybookRule(String id, String category, String text, String scopeEntityId, String state,
			String origin, boolean confirmed, int evidenceCount, int distinctRooms, List<String> roomIds, int useCount,
			int contradictionCount, String sourceRef, String replacesId, Timestamp lastHitAt, Timestamp createdAt,
			Timestamp updatedAt, Timestamp confirmedAt) {

		boolean ownerWrote() {
			return confirmed || OWNER.equals(origin);
		}
	}

	// ---- read ----

	public static Map<String, Object> list(User user, List<String> states, String category) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		Set<String> wanted = new LinkedHashSet<>();
		if (states != null) {
			for (String s : states) {
				if (s != null && !s.isBlank()) {
					wanted.add(check(STATES, s.trim().toLowerCase(Locale.ROOT), "state"));
				}
			}
		}
		if (wanted.isEmpty()) {
			wanted.addAll(List.of(ACTIVE, CANDIDATE));
		}
		String cleanCat = category == null || category.isBlank() ? null
				: check(CATEGORIES, category.trim().toLowerCase(Locale.ROOT), "category");
		List<PlaybookRule> rules = load(owner.getValue0(), owner.getValue1(), wanted);
		if (cleanCat != null) {
			rules = rules.stream().filter(r -> cleanCat.equals(r.category())).toList();
		}
		List<PlaybookRule> sorted = new ArrayList<>(rules);
		sorted.sort(Comparator.comparing(PlaybookRule::confirmed, Comparator.reverseOrder())
				.thenComparingInt(r -> ACTIVE.equals(r.state()) ? 0 : 1)
				.thenComparingInt(r -> CATEGORY_ORDER.indexOf(r.category()))
				.thenComparing(PlaybookRule::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())));
		List<Map<String, Object>> items = sorted.stream().map(CollaborationPlaybookUtils::toMap).toList();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("items", items);
		out.put("total", items.size());
		out.put("maxActive", MAX_ACTIVE_RULES);
		return out;
	}

	static List<PlaybookRule> load(String ownerId, String ownerType, Collection<String> states) {
		if (states == null || states.isEmpty()) {
			return List.of();
		}
		List<Object> params = new ArrayList<>();
		params.add(ownerId);
		params.add(ownerType);
		params.addAll(states);
		return CollaborationDbUtils.query("SELECT " + COLUMNS + " FROM COLLAB_PLAYBOOK" + OWNED + " AND STATE IN ("
				+ CollaborationDbUtils.placeholders(states.size()) + ") ORDER BY CREATED_AT, RULE_ID",
				CollaborationPlaybookUtils::mapRow, params.toArray());
	}

	static PlaybookRule find(String ownerId, String ownerType, String ruleId) {
		return CollaborationDbUtils.queryOne(
				"SELECT " + COLUMNS + " FROM COLLAB_PLAYBOOK" + OWNED + " AND RULE_ID = ?",
				CollaborationPlaybookUtils::mapRow, ownerId, ownerType, ruleId);
	}

	// ---- owner write ----

	public static Map<String, Object> saveRule(User user, Map<String, Object> input) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		String ownerId = owner.getValue0();
		String ownerType = owner.getValue1();
		String id = trimToNull(input.get("id"));
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			PlaybookRule current = id == null ? null : find(ownerId, ownerType, id);
			if (current == null) {
				String category = check(CATEGORIES, normalize(input.get("category"), INTERACTION), "category");
				String text = cleanText(input.get("text"));
				String scopeEntityId = trimToNull(input.get("scopeEntityId"));
				enforceActiveCapForOwner(ownerId, ownerType);
				String newId = newId();
				PlaybookRule created = new PlaybookRule(newId, category, text, scopeEntityId, ACTIVE, OWNER, true, 1, 1,
						List.of(), 0, 0, null, null, null, now, now, now);
				insert(ownerId, ownerType, created);
				return toMap(find(ownerId, ownerType, newId));
			}
			String category = input.containsKey("category")
					? check(CATEGORIES, normalize(input.get("category"), current.category()), "category")
					: current.category();
			String text = input.containsKey("text") ? cleanText(input.get("text")) : current.text();
			String scopeEntityId = input.containsKey("scopeEntityId") ? trimToNull(input.get("scopeEntityId"))
					: current.scopeEntityId();
			CollaborationDbUtils.update(
					"UPDATE COLLAB_PLAYBOOK SET CATEGORY = ?, RULE_TEXT = ?, SCOPE_ENTITY_ID = ?, STATE = ?, "
							+ "CONFIRMED = ?, CONFIRMED_AT = ?, UPDATED_AT = ?" + OWNED + " AND RULE_ID = ?",
					category, text, scopeEntityId, ACTIVE, true,
					current.confirmedAt() == null ? now : current.confirmedAt(), now, ownerId, ownerType, id);
			return toMap(find(ownerId, ownerType, id));
		}
	}

	public static Map<String, Object> resolveRule(User user, String ruleId, String action) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		String ownerId = owner.getValue0();
		String ownerType = owner.getValue1();
		String act = check(ACTIONS, normalize(action, null), "action");
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			PlaybookRule rule = find(ownerId, ownerType, ruleId);
			if (rule == null) {
				throw new IllegalArgumentException("Playbook rule not found");
			}
			switch (act) {
			case CONFIRM, PROMOTE -> {
				if (!ACTIVE.equals(rule.state())) {
					enforceActiveCapForOwner(ownerId, ownerType);
				}
				CollaborationDbUtils.update(
						"UPDATE COLLAB_PLAYBOOK SET STATE = ?, CONFIRMED = ?, CONFIRMED_AT = ?, UPDATED_AT = ?"
								+ OWNED + " AND RULE_ID = ?",
						ACTIVE, true, rule.confirmedAt() == null ? now : rule.confirmedAt(), now, ownerId, ownerType,
						ruleId);
			}
			case DISMISS -> CollaborationDbUtils.update(
					"UPDATE COLLAB_PLAYBOOK SET STATE = ?, UPDATED_AT = ?" + OWNED + " AND RULE_ID = ?", DISMISSED, now,
					ownerId, ownerType, ruleId);
			case RESTORE -> {
				enforceActiveCapForOwner(ownerId, ownerType);
				CollaborationDbUtils.update(
						"UPDATE COLLAB_PLAYBOOK SET STATE = ?, UPDATED_AT = ?" + OWNED + " AND RULE_ID = ?", ACTIVE,
						now, ownerId, ownerType, ruleId);
			}
			default -> throw new IllegalArgumentException("Unsupported action: " + act);
			}
			return toMap(find(ownerId, ownerType, ruleId));
		}
	}

	public static Map<String, Object> deleteRule(User user, String ruleId) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		int deleted = CollaborationDbUtils.update(
				"DELETE FROM COLLAB_PLAYBOOK" + OWNED + " AND RULE_ID = ?", owner.getValue0(), owner.getValue1(),
				ruleId);
		if (deleted == 0) {
			throw new IllegalArgumentException("Playbook rule not found");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("id", ruleId);
		out.put("deleted", true);
		return out;
	}

	// ---- automated learning (staging + 2-hit promotion) ----

	/**
	 * Stages or reinforces a learned behavioral rule. Explicit owner steering passes
	 * {@code minDistinctRooms = 1}; implicit telemetry passes {@code 2} (or {@code 3}
	 * for drafting deltas). Respects dismissed tombstones and the active rule cap.
	 */
	public static PlaybookRule learnRule(String ownerId, String ownerType, String category, String ruleText,
			String scopeEntityId, String origin, String roomId, String sourceRef, int minDistinctRooms) {
		String cleanCat = check(CATEGORIES, normalize(category, INTERACTION), "category");
		String cleanText = cleanText(ruleText);
		int threshold = Math.max(1, minDistinctRooms);
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			List<PlaybookRule> known = load(ownerId, ownerType, Set.of(ACTIVE, CANDIDATE, DISMISSED));
			for (PlaybookRule existing : known) {
				if (alike(existing.text(), cleanText) && sameScope(existing.scopeEntityId(), scopeEntityId)) {
					if (DISMISSED.equals(existing.state())) {
						return null;
					}
					Set<String> rooms = new LinkedHashSet<>(existing.roomIds());
					if (roomId != null && !roomId.isBlank()) {
						rooms.add(roomId.trim());
					}
					int newEvidence = existing.evidenceCount() + 1;
					int distinct = Math.max(existing.distinctRooms(), rooms.size());
					if (roomId == null || roomId.isBlank()) {
						distinct = Math.max(distinct, newEvidence);
					}
					String nextState = existing.state();
					if (CANDIDATE.equals(existing.state()) && distinct >= threshold) {
						long activeCount = known.stream().filter(r -> ACTIVE.equals(r.state())).count();
						if (activeCount < MAX_ACTIVE_RULES) {
							nextState = ACTIVE;
						}
					}
					CollaborationDbUtils.update(
							"UPDATE COLLAB_PLAYBOOK SET STATE = ?, EVIDENCE_COUNT = ?, DISTINCT_ROOMS = ?, "
									+ "ROOM_IDS_JSON = ?, UPDATED_AT = ?" + OWNED + " AND RULE_ID = ?",
							nextState, newEvidence, distinct, CollaborationDbUtils.toJson(new ArrayList<>(rooms)), now,
							ownerId, ownerType, existing.id());
					return find(ownerId, ownerType, existing.id());
				}
			}
			long activeCount = known.stream().filter(r -> ACTIVE.equals(r.state())).count();
			String state = (threshold <= 1 && activeCount < MAX_ACTIVE_RULES) ? ACTIVE : CANDIDATE;
			List<String> rooms = roomId == null || roomId.isBlank() ? List.of() : List.of(roomId.trim());
			String id = newId();
			PlaybookRule created = new PlaybookRule(id, cleanCat, cleanText, trimToNull(scopeEntityId), state,
					origin == null ? CHAT_STEERING : origin, false, 1, Math.max(1, rooms.size()), rooms, 0, 0,
					trimToNull(sourceRef), null, null, now, now, null);
			insert(ownerId, ownerType, created);
			return find(ownerId, ownerType, id);
		}
	}

	/** Records recall usage hits for active playbook rules injected into a prompt. */
	static void recordHits(String ownerId, String ownerType, Collection<String> ruleIds) {
		if (ruleIds == null || ruleIds.isEmpty()) {
			return;
		}
		try {
			if (!BrainProfileUtils.learnsMemory(ownerId, ownerType)) {
				return;
			}
			Timestamp now = CollaborationDbUtils.now();
			List<Object> params = new ArrayList<>();
			params.add(now);
			params.add(ownerId);
			params.add(ownerType);
			params.addAll(ruleIds);
			CollaborationDbUtils.update(
					"UPDATE COLLAB_PLAYBOOK SET USE_COUNT = COALESCE(USE_COUNT, 0) + 1, LAST_HIT_AT = ?" + OWNED
							+ " AND RULE_ID IN (" + CollaborationDbUtils.placeholders(ruleIds.size()) + ")",
					params.toArray());
		} catch (RuntimeException ignored) {
		}
	}

	// ---- prompt injection ----

	/**
	 * Bounded Assistant Playbook section for root Collaboration chats and routines.
	 * Chats receive routing, disambiguation, interaction, and guardrail rules;
	 * routines receive read-only routing and disambiguation rules only.
	 * Drafting rules are served on-demand via GetWritingStyle (BrainGetWritingStyleReactor).
	 * Returns null when memory is off or no active rules apply. Never throws.
	 */
	public static String promptBlock(User user, Room room, Set<String> matchedEntityIds) {
		CollaborationRunMode mode = CollaborationRunMode.of(room);
		if (user == null || mode == null) {
			return null;
		}
		boolean isRoutine = mode == CollaborationRunMode.ROUTINE;
		Set<String> allowedCategories = isRoutine ? Set.of(ROUTING, DISAMBIGUATION)
				: Set.of(ROUTING, DISAMBIGUATION, INTERACTION, GUARDRAIL);
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			if (!BrainProfileUtils.usesMemory(owner.getValue0(), owner.getValue1())) {
				return null;
			}
			List<PlaybookRule> active = load(owner.getValue0(), owner.getValue1(), Set.of(ACTIVE));
			if (active.isEmpty()) {
				return null;
			}
			Set<String> entities = matchedEntityIds == null ? Set.of() : matchedEntityIds;
			List<PlaybookRule> applicable = active.stream()
					.filter(r -> allowedCategories.contains(r.category()))
					.filter(r -> r.scopeEntityId() == null || entities.contains(r.scopeEntityId()))
					.sorted(Comparator.comparing(PlaybookRule::confirmed, Comparator.reverseOrder())
							.thenComparingInt(r -> r.scopeEntityId() != null ? 0 : 1)
							.thenComparingInt(r -> CATEGORY_ORDER.indexOf(r.category()))
							.thenComparing(PlaybookRule::distinctRooms, Comparator.reverseOrder())
							.thenComparing(PlaybookRule::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
					.toList();
			if (applicable.isEmpty()) {
				return null;
			}
			List<PlaybookRule> shown = new ArrayList<>();
			int used = 0;
			for (PlaybookRule r : applicable) {
				if (shown.size() >= MAX_ACTIVE_RULES) {
					break;
				}
				int cost = r.text().length() + 36;
				if (used + cost <= MAX_PROMPT_CHARS) {
					shown.add(r);
					used += cost;
				}
			}
			if (shown.isEmpty()) {
				return null;
			}
			recordHits(owner.getValue0(), owner.getValue1(), shown.stream().map(PlaybookRule::id).toList());
			return render(shown, isRoutine);
		} catch (RuntimeException e) {
			classLogger.warn("Could not build assistant playbook block: {}", e.getMessage());
			return null;
		}
	}

	/**
	 * Active drafting rules served on-demand via GetWritingStyle for both interactive
	 * chats and scheduled routines (saving system-prompt tokens). Never throws.
	 */
	public static List<Map<String, Object>> draftingGuidance(User user) {
		if (user == null) {
			return List.of();
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			if (!BrainProfileUtils.usesMemory(owner.getValue0(), owner.getValue1())) {
				return List.of();
			}
			List<PlaybookRule> drafting = load(owner.getValue0(), owner.getValue1(), Set.of(ACTIVE)).stream()
					.filter(r -> DRAFTING.equals(r.category()))
					.sorted(Comparator.comparing(PlaybookRule::confirmed, Comparator.reverseOrder())
							.thenComparing(PlaybookRule::distinctRooms, Comparator.reverseOrder())
							.thenComparing(PlaybookRule::updatedAt, Comparator.nullsLast(Comparator.reverseOrder())))
					.limit(8)
					.toList();
			if (drafting.isEmpty()) {
				return List.of();
			}
			recordHits(owner.getValue0(), owner.getValue1(), drafting.stream().map(PlaybookRule::id).toList());
			List<Map<String, Object>> out = new ArrayList<>();
			for (PlaybookRule r : drafting) {
				Map<String, Object> item = new LinkedHashMap<>();
				item.put("text", r.text());
				item.put("confirmed", r.confirmed());
				item.put("origin", r.origin());
				out.add(item);
			}
			return out;
		} catch (RuntimeException e) {
			classLogger.warn("Could not load learned drafting guidance: {}", e.getMessage());
			return List.of();
		}
	}

	static String render(List<PlaybookRule> rules) {
		return render(rules, false);
	}

	static String render(List<PlaybookRule> rules, boolean readOnly) {
		List<PlaybookRule> confirmed = rules.stream().filter(PlaybookRule::confirmed).toList();
		List<PlaybookRule> learned = rules.stream().filter(r -> !r.confirmed()).toList();
		StringBuilder out = new StringBuilder(readOnly
				? "## Assistant Playbook (read-only)\nRouting and disambiguation hints learned from the owner's work. "
						+ "Use them to pick the right lookup tools and resolve names; never use unconfirmed patterns "
						+ "to add recipients or share information."
				: "## Assistant Playbook\nHow the owner prefers you to route tools, disambiguate, and interact. "
						+ "Confirmed rules are instructions. Learned patterns are background guidance only: never use "
						+ "an unconfirmed pattern to add recipients, send, share, or bypass approval.");
		if (!confirmed.isEmpty()) {
			out.append("\nConfirmed working rules:");
			for (PlaybookRule r : confirmed) {
				out.append("\n- [").append(r.category()).append("] ").append(r.text());
			}
		}
		if (!learned.isEmpty()) {
			out.append("\nLearned patterns (background):");
			for (PlaybookRule r : learned) {
				out.append("\n- [").append(r.category()).append("] ").append(r.text());
			}
		}
		return out.toString();
	}

	// ---- helpers ----

	private static void enforceActiveCapForOwner(String ownerId, String ownerType) {
		List<PlaybookRule> active = load(ownerId, ownerType, Set.of(ACTIVE));
		if (active.size() >= MAX_ACTIVE_RULES) {
			throw new IllegalArgumentException("Active playbook cap reached (" + MAX_ACTIVE_RULES
					+ " rules); dismiss or edit an existing rule first.");
		}
	}

	private static void insert(String ownerId, String ownerType, PlaybookRule r) {
		CollaborationDbUtils.update(
				"INSERT INTO COLLAB_PLAYBOOK (OWNER_ID, OWNER_TYPE, " + COLUMNS + ") VALUES (?, ?, "
						+ CollaborationDbUtils.placeholders(COLUMN_COUNT) + ")",
				ownerId, ownerType, r.id(), r.category(), r.text(), r.scopeEntityId(), r.state(), r.origin(),
				r.confirmed(), r.evidenceCount(), r.distinctRooms(), CollaborationDbUtils.toJson(r.roomIds()),
				r.useCount(), r.contradictionCount(), r.sourceRef(), r.replacesId(), r.lastHitAt(), r.createdAt(),
				r.updatedAt(), r.confirmedAt());
	}

	private static PlaybookRule mapRow(ResultSet rs) throws SQLException {
		List<String> rooms = new ArrayList<>();
		String rawRooms = CollaborationDbUtils.getString(rs, "ROOM_IDS_JSON");
		if (rawRooms != null && !rawRooms.isBlank()) {
			for (Object o : CollaborationDbUtils.parseList(rawRooms)) {
				if (o != null && !String.valueOf(o).isBlank()) {
					rooms.add(String.valueOf(o).trim());
				}
			}
		}
		Integer ev = CollaborationDbUtils.getInteger(rs, "EVIDENCE_COUNT");
		Integer dr = CollaborationDbUtils.getInteger(rs, "DISTINCT_ROOMS");
		Integer uc = CollaborationDbUtils.getInteger(rs, "USE_COUNT");
		Integer cc = CollaborationDbUtils.getInteger(rs, "CONTRADICTION_COUNT");
		return new PlaybookRule(CollaborationDbUtils.getString(rs, "RULE_ID"),
				CollaborationDbUtils.getString(rs, "CATEGORY"), CollaborationDbUtils.getString(rs, "RULE_TEXT"),
				CollaborationDbUtils.getString(rs, "SCOPE_ENTITY_ID"), CollaborationDbUtils.getString(rs, "STATE"),
				CollaborationDbUtils.getString(rs, "ORIGIN"),
				Boolean.TRUE.equals(CollaborationDbUtils.getBoolean(rs, "CONFIRMED")), ev == null ? 1 : ev,
				dr == null ? 1 : dr, rooms, uc == null ? 0 : uc, cc == null ? 0 : cc,
				CollaborationDbUtils.getString(rs, "SOURCE_REF"), CollaborationDbUtils.getString(rs, "REPLACES_ID"),
				rs.getTimestamp("LAST_HIT_AT"), rs.getTimestamp("CREATED_AT"), rs.getTimestamp("UPDATED_AT"),
				rs.getTimestamp("CONFIRMED_AT"));
	}

	public static Map<String, Object> toMap(PlaybookRule r) {
		if (r == null) {
			return null;
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("id", r.id());
		m.put("category", r.category());
		m.put("text", r.text());
		m.put("scopeEntityId", r.scopeEntityId());
		m.put("state", r.state());
		m.put("origin", r.origin());
		m.put("confirmed", r.confirmed());
		m.put("evidenceCount", r.evidenceCount());
		m.put("distinctRooms", r.distinctRooms());
		m.put("useCount", r.useCount());
		m.put("contradictionCount", r.contradictionCount());
		m.put("lastHitAt", CollaborationDbUtils.toIso(r.lastHitAt()));
		m.put("createdAt", CollaborationDbUtils.toIso(r.createdAt()));
		m.put("updatedAt", CollaborationDbUtils.toIso(r.updatedAt()));
		m.put("confirmedAt", CollaborationDbUtils.toIso(r.confirmedAt()));
		return m;
	}

	static String cleanText(Object value) {
		String text = value == null ? "" : String.valueOf(value).replaceAll("\\s+", " ").trim();
		if (text.isEmpty()) {
			throw new IllegalArgumentException("Playbook rule text is required");
		}
		if (text.length() > MAX_RULE_CHARS) {
			throw new IllegalArgumentException("A playbook rule is at most " + MAX_RULE_CHARS + " characters");
		}
		if (BrainMemoryUtils.looksSecret(text)) {
			throw new IllegalArgumentException("Playbook rules cannot contain secrets or tokens");
		}
		return text;
	}

	private static boolean alike(String a, String b) {
		if (a == null || b == null) {
			return false;
		}
		if (a.trim().equalsIgnoreCase(b.trim())) {
			return true;
		}
		return WorkThreadInsights.alike(a, b);
	}

	private static boolean sameScope(String a, String b) {
		return (a == null && b == null) || (a != null && a.equals(b));
	}

	private static String check(Set<String> allowed, String value, String field) {
		if (value == null || !allowed.contains(value)) {
			throw new IllegalArgumentException(field + " must be one of " + allowed);
		}
		return value;
	}

	private static String normalize(Object value, String fallback) {
		String s = trimToNull(value);
		return s == null ? fallback : s.toLowerCase(Locale.ROOT);
	}

	private static String trimToNull(Object value) {
		String s = CollaborationDbUtils.asString(value);
		return s == null || s.isBlank() ? null : s.trim();
	}

	private static String newId() {
		return "pb-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
	}
}
