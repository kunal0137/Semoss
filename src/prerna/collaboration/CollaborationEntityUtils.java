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
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.javatuples.Pair;

import prerna.auth.User;
import prerna.engine.impl.model.Room;

/**
 * Tier-0 Working Entity & Source Map ({@code COLLAB_ENTITY}) for live-first mode
 * ({@code COLLAB_BRAIN=false}). Tracks a hard-capped working set of the owner's
 * recurring people, workstreams, source anchors (OneDrive folders, Teams chats), and
 * acronyms deterministically from live tool usage and explicit saves, with exponential
 * 30-day recency decay and bounded prompt injection.
 */
public final class CollaborationEntityUtils {

	private static final Logger classLogger = LogManager.getLogger(CollaborationEntityUtils.class);

	public static final String PERSON = "person";
	public static final String WORKSTREAM = "workstream";
	public static final String SOURCE_ANCHOR = "source_anchor";
	public static final String ACRONYM = "acronym";
	public static final Set<String> TYPES = Set.of(PERSON, WORKSTREAM, SOURCE_ANCHOR, ACRONYM);

	public static final String ACTIVE = "active";
	public static final String DISMISSED = "dismissed";
	public static final Set<String> STATES = Set.of(ACTIVE, DISMISSED);

	public static final String CONFIRM = "confirm";
	public static final String DISMISS = "dismiss";
	public static final String RESTORE = "restore";
	public static final Set<String> ACTIONS = Set.of(CONFIRM, DISMISS, RESTORE);

	public static final int MAX_ACTIVE_ENTITIES = 40;
	public static final int MAX_PROMPT_ITEMS = 12;
	public static final int MAX_PROMPT_CHARS = 1200;
	public static final int CORE_ENTITY_SLOTS = 5;
	public static final int MAX_SUMMARY_CHARS = 200;
	public static final int MAX_ALIASES = 8;
	private static final double HALF_LIFE_DAYS = 30.0;

	private static final String LOCK = "entity_map";
	private static final String OWNED = " WHERE OWNER_ID = ? AND OWNER_TYPE = ?";
	private static final String COLUMNS = "ENTITY_ID, ENTITY_TYPE, CANONICAL_NAME, NAME_NORM, ALIASES_JSON, SUMMARY, "
			+ "ANCHORS_JSON, STATE, CONFIRMED, HIT_COUNT, INTERACTION_SCORE, LAST_SEEN_AT, CREATED_AT, UPDATED_AT";
	private static final int COLUMN_COUNT = 14;

	private CollaborationEntityUtils() {
	}

	public record Entity(String id, String type, String canonicalName, String nameNorm, List<String> aliases,
			String summary, Map<String, Object> anchors, String state, boolean confirmed, int hitCount,
			int interactionScore, Timestamp lastSeenAt, Timestamp createdAt, Timestamp updatedAt) {
	}

	// ---- deterministic live touch (0 LLM calls) ----

	/**
	 * Records a deterministic interaction hit against an entity, creating or reinforcing
	 * its card in {@code COLLAB_ENTITY} while respecting keep-out rules and the active cap.
	 */
	public static Entity touch(String ownerId, String ownerType, String entityType, String canonicalName,
			Collection<String> aliases, String summary, Map<String, Object> anchors) {
		if (ownerId == null || ownerType == null || canonicalName == null || canonicalName.isBlank()) {
			return null;
		}
		String type = TYPES.contains(norm(entityType)) ? norm(entityType) : WORKSTREAM;
		String cleanName = clip(canonicalName.replaceAll("\\s+", " ").trim(), 120);
		String key = norm(cleanName);
		if (key.length() < 2 || BrainMemoryUtils.looksSecret(cleanName)) {
			return null;
		}
		// Never track excluded people or domains
		if (PERSON.equals(type) && isExcludedPerson(ownerId, ownerType, cleanName, aliases)) {
			return null;
		}
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			List<Entity> all = load(ownerId, ownerType, Set.of(ACTIVE, DISMISSED));
			Entity match = findMatching(all, type, key, aliases);
			if (match != null) {
				if (DISMISSED.equals(match.state())) {
					return null;
				}
				Set<String> mergedAliases = new LinkedHashSet<>(match.aliases());
				addAliases(mergedAliases, aliases, cleanName);
				Map<String, Object> mergedAnchors = new LinkedHashMap<>(match.anchors());
				if (anchors != null) {
					anchors.forEach((k, v) -> {
						if (k != null && v != null && !String.valueOf(v).isBlank()
								&& !BrainMemoryUtils.looksSecret(String.valueOf(v))) {
							mergedAnchors.put(k, v);
						}
					});
				}
				String nextSummary = match.summary();
				if ((nextSummary == null || nextSummary.isBlank()) && summary != null && !summary.isBlank()
						&& !BrainMemoryUtils.looksSecret(summary)) {
					nextSummary = clip(summary.replaceAll("\\s+", " ").trim(), MAX_SUMMARY_CHARS);
				}
				int nextHits = match.hitCount() + 1;
				int nextScore = Math.min(100, computeScore(nextHits, now, now));
				CollaborationDbUtils.update(
						"UPDATE COLLAB_ENTITY SET ALIASES_JSON = ?, SUMMARY = ?, ANCHORS_JSON = ?, HIT_COUNT = ?, "
								+ "INTERACTION_SCORE = ?, LAST_SEEN_AT = ?, UPDATED_AT = ?" + OWNED
								+ " AND ENTITY_ID = ?",
						CollaborationDbUtils.toJson(capList(mergedAliases, MAX_ALIASES)), nextSummary,
						CollaborationDbUtils.toJson(mergedAnchors), nextHits, nextScore, now, now, ownerId, ownerType,
						match.id());
				return find(ownerId, ownerType, match.id());
			}

			Set<String> cleanAliases = new LinkedHashSet<>();
			addAliases(cleanAliases, aliases, cleanName);
			Map<String, Object> cleanAnchors = new LinkedHashMap<>();
			if (anchors != null) {
				anchors.forEach((k, v) -> {
					if (k != null && v != null && !String.valueOf(v).isBlank()
							&& !BrainMemoryUtils.looksSecret(String.valueOf(v))) {
						cleanAnchors.put(k, v);
					}
				});
			}
			String cleanSummary = summary != null && !summary.isBlank() && !BrainMemoryUtils.looksSecret(summary)
					? clip(summary.replaceAll("\\s+", " ").trim(), MAX_SUMMARY_CHARS)
					: null;
			String id = newId();
			Entity created = new Entity(id, type, cleanName, key, capList(cleanAliases, MAX_ALIASES), cleanSummary,
					cleanAnchors, ACTIVE, false, 1, computeScore(1, now, now), now, now, now);
			insert(ownerId, ownerType, created);
			evictOverCapLocked(ownerId, ownerType, now);
			return find(ownerId, ownerType, id);
		}
	}

	/** Matches entity canonical names and aliases appearing in {@code text} for the signed-in owner. */
	public static Set<String> matchText(User user, String text) {
		if (user == null || text == null || text.isBlank()) {
			return Set.of();
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			return matchText(owner.getValue0(), owner.getValue1(), text);
		} catch (RuntimeException e) {
			return Set.of();
		}
	}

	/** Matches entity canonical names and aliases appearing in {@code text} for live-mode scoping. */
	public static Set<String> matchText(String ownerId, String ownerType, String text) {
		if (ownerId == null || ownerType == null || text == null || text.isBlank()) {
			return Set.of();
		}
		String lower = " " + text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9@._-]+", " ") + " ";
		Set<String> matched = new LinkedHashSet<>();
		for (Entity e : load(ownerId, ownerType, Set.of(ACTIVE))) {
			if (containsTerm(lower, e.nameNorm())) {
				matched.add(e.id());
				continue;
			}
			for (String alias : e.aliases()) {
				if (containsTerm(lower, norm(alias))) {
					matched.add(e.id());
					break;
				}
			}
		}
		return matched;
	}

	// ---- owner CRUD ----

	public static Map<String, Object> list(User user, List<String> states, String entityType) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		Set<String> wanted = new LinkedHashSet<>();
		if (states != null) {
			for (String s : states) {
				if (s != null && !s.isBlank()) {
					wanted.add(check(STATES, norm(s), "state"));
				}
			}
		}
		if (wanted.isEmpty()) {
			wanted.add(ACTIVE);
		}
		String cleanType = entityType == null || entityType.isBlank() ? null : check(TYPES, norm(entityType), "type");
		List<Entity> rows = new ArrayList<>(load(owner.getValue0(), owner.getValue1(), wanted));
		if (cleanType != null) {
			rows.removeIf(e -> !cleanType.equals(e.type()));
		}
		rows.sort(Comparator.comparing(Entity::confirmed, Comparator.reverseOrder())
				.thenComparing(Entity::interactionScore, Comparator.reverseOrder())
				.thenComparing(Entity::lastSeenAt, Comparator.nullsLast(Comparator.reverseOrder())));
		List<Map<String, Object>> items = rows.stream().map(CollaborationEntityUtils::toMap).toList();
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("items", items);
		out.put("total", items.size());
		out.put("maxActive", MAX_ACTIVE_ENTITIES);
		return out;
	}

	@SuppressWarnings("unchecked")
	public static Map<String, Object> saveEntity(User user, Map<String, Object> input) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		String ownerId = owner.getValue0();
		String ownerType = owner.getValue1();
		String id = trimToNull(input.get("id"));
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			Entity current = id == null ? null : find(ownerId, ownerType, id);
			String type = input.containsKey("type") ? check(TYPES, norm(input.get("type")), "type")
					: (current == null ? WORKSTREAM : current.type());
			String name = input.containsKey("name") ? clip(cleanRequired(input.get("name"), "name"), 120)
					: (current == null ? cleanRequired(null, "name") : current.canonicalName());
			if (BrainMemoryUtils.looksSecret(name)) {
				throw new IllegalArgumentException("Entity name cannot contain secrets");
			}
			String summary = input.containsKey("summary") ? trimToNull(input.get("summary"))
					: (current == null ? null : current.summary());
			if (summary != null) {
				if (BrainMemoryUtils.looksSecret(summary)) {
					throw new IllegalArgumentException("Entity summary cannot contain secrets");
				}
				summary = clip(summary.replaceAll("\\s+", " ").trim(), MAX_SUMMARY_CHARS);
			}
			List<String> aliases = current == null ? new ArrayList<>() : new ArrayList<>(current.aliases());
			if (input.get("aliases") instanceof Collection<?> rawAliases) {
				Set<String> set = new LinkedHashSet<>();
				addAliases(set, rawAliases.stream().map(String::valueOf).toList(), name);
				aliases = capList(set, MAX_ALIASES);
			}
			Map<String, Object> anchors = current == null ? new LinkedHashMap<>() : new LinkedHashMap<>(current.anchors());
			if (input.get("anchors") instanceof Map<?, ?> rawAnchors) {
				anchors.clear();
				rawAnchors.forEach((k, v) -> {
					if (k != null && v != null && !String.valueOf(v).isBlank()) {
						anchors.put(String.valueOf(k), v);
					}
				});
			}
			if (current == null) {
				String newId = newId();
				Entity created = new Entity(newId, type, name, norm(name), aliases, summary, anchors, ACTIVE, true, 1,
						50, now, now, now);
				insert(ownerId, ownerType, created);
				evictOverCapLocked(ownerId, ownerType, now);
				return toMap(find(ownerId, ownerType, newId));
			}
			CollaborationDbUtils.update(
					"UPDATE COLLAB_ENTITY SET ENTITY_TYPE = ?, CANONICAL_NAME = ?, NAME_NORM = ?, ALIASES_JSON = ?, "
							+ "SUMMARY = ?, ANCHORS_JSON = ?, STATE = ?, CONFIRMED = ?, UPDATED_AT = ?" + OWNED
							+ " AND ENTITY_ID = ?",
					type, name, norm(name), CollaborationDbUtils.toJson(aliases), summary,
					CollaborationDbUtils.toJson(anchors), ACTIVE, true, now, ownerId, ownerType, id);
			return toMap(find(ownerId, ownerType, id));
		}
	}

	public static Map<String, Object> resolveEntity(User user, String entityId, String action) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		String act = check(ACTIONS, norm(action), "action");
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, owner.getValue0(), owner.getValue1())) {
			Entity entity = find(owner.getValue0(), owner.getValue1(), entityId);
			if (entity == null) {
				throw new IllegalArgumentException("Entity not found");
			}
			switch (act) {
			case CONFIRM -> CollaborationDbUtils.update(
					"UPDATE COLLAB_ENTITY SET STATE = ?, CONFIRMED = ?, UPDATED_AT = ?" + OWNED + " AND ENTITY_ID = ?",
					ACTIVE, true, now, owner.getValue0(), owner.getValue1(), entityId);
			case DISMISS -> CollaborationDbUtils.update(
					"UPDATE COLLAB_ENTITY SET STATE = ?, UPDATED_AT = ?" + OWNED + " AND ENTITY_ID = ?", DISMISSED, now,
					owner.getValue0(), owner.getValue1(), entityId);
			case RESTORE -> CollaborationDbUtils.update(
					"UPDATE COLLAB_ENTITY SET STATE = ?, UPDATED_AT = ?" + OWNED + " AND ENTITY_ID = ?", ACTIVE, now,
					owner.getValue0(), owner.getValue1(), entityId);
			default -> throw new IllegalArgumentException("Unsupported action: " + act);
			}
			return toMap(find(owner.getValue0(), owner.getValue1(), entityId));
		}
	}

	public static Map<String, Object> deleteEntity(User user, String entityId) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		int deleted = CollaborationDbUtils.update("DELETE FROM COLLAB_ENTITY" + OWNED + " AND ENTITY_ID = ?",
				owner.getValue0(), owner.getValue1(), entityId);
		if (deleted == 0) {
			throw new IllegalArgumentException("Entity not found");
		}
		Map<String, Object> out = new LinkedHashMap<>();
		out.put("id", entityId);
		out.put("deleted", true);
		return out;
	}

	// ---- decay & pruning ----

	/** Recalculates decayed interaction scores and evicts lowest-scored unconfirmed entities over cap. */
	public static int decayAndPrune(String ownerId, String ownerType) {
		Timestamp now = CollaborationDbUtils.now();
		synchronized (CollaborationDbUtils.ownerLock(LOCK, ownerId, ownerType)) {
			List<Entity> active = load(ownerId, ownerType, Set.of(ACTIVE));
			for (Entity e : active) {
				int score = computeScore(e.hitCount(), e.lastSeenAt(), now);
				if (score != e.interactionScore()) {
					CollaborationDbUtils.update(
							"UPDATE COLLAB_ENTITY SET INTERACTION_SCORE = ?" + OWNED + " AND ENTITY_ID = ?", score,
							ownerId, ownerType, e.id());
				}
			}
			return evictOverCapLocked(ownerId, ownerType, now);
		}
	}

	private static int evictOverCapLocked(String ownerId, String ownerType, Timestamp now) {
		List<Entity> active = load(ownerId, ownerType, Set.of(ACTIVE));
		if (active.size() <= MAX_ACTIVE_ENTITIES) {
			return 0;
		}
		List<Entity> evictable = active.stream().filter(e -> !e.confirmed())
				.sorted(Comparator.comparingInt(Entity::interactionScore)
						.thenComparing(Entity::lastSeenAt, Comparator.nullsFirst(Comparator.naturalOrder())))
				.toList();
		int toRemove = active.size() - MAX_ACTIVE_ENTITIES;
		int removed = 0;
		for (Entity e : evictable) {
			if (removed >= toRemove) {
				break;
			}
			CollaborationDbUtils.update("DELETE FROM COLLAB_ENTITY" + OWNED + " AND ENTITY_ID = ?", ownerId, ownerType,
					e.id());
			removed++;
		}
		return removed;
	}

	// ---- prompt block ----

	/**
	 * Deterministically seeds confirmed workstreams and VIP people from onboarding
	 * ({@code BRAIN_PROFILE.WORK_CONTEXT} and {@code BRAIN_PERSON.IS_VIP}) so the first chat
	 * starts with the owner's core working context (0 LLM calls). Never throws.
	 */
	public static int seedFromOnboarding(User user) {
		if (user == null) {
			return 0;
		}
		int seeded = 0;
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			String ownerId = owner.getValue0();
			String ownerType = owner.getValue1();
			String workContext = CollaborationDbUtils.queryOne(
					"SELECT WORK_CONTEXT FROM BRAIN_PROFILE" + OWNED,
					rs -> CollaborationDbUtils.getString(rs, "WORK_CONTEXT"), ownerId, ownerType);
			if (workContext != null && !workContext.isBlank()) {
				for (String rawLine : workContext.split("\\R")) {
					String line = rawLine.replaceFirst("^[-*\\u2022\\s]+", "").trim();
					if (line.length() < 2 || seeded >= 12) {
						continue;
					}
					String name = line;
					String summary = null;
					int sep = line.indexOf(':');
					if (sep > 1 && sep < 60) {
						name = line.substring(0, sep).trim();
						summary = line.substring(sep + 1).trim();
					}
					Entity e = touch(ownerId, ownerType, WORKSTREAM, name, List.of(), summary, Map.of());
					if (e != null && !e.confirmed()) {
						CollaborationDbUtils.update(
								"UPDATE COLLAB_ENTITY SET CONFIRMED = ?, INTERACTION_SCORE = ?, UPDATED_AT = ?"
										+ OWNED + " AND ENTITY_ID = ?",
								true, Math.max(e.interactionScore(), 60), CollaborationDbUtils.now(), ownerId,
								ownerType, e.id());
						seeded++;
					}
				}
			}
			List<String[]> vips = CollaborationDbUtils.query(
					"SELECT DISPLAY_NAME, EMAIL_NORM, JOB_TITLE FROM BRAIN_PERSON" + OWNED + " AND IS_VIP = ?",
					rs -> new String[] { CollaborationDbUtils.getString(rs, "DISPLAY_NAME"),
							CollaborationDbUtils.getString(rs, "EMAIL_NORM"),
							CollaborationDbUtils.getString(rs, "JOB_TITLE") },
					ownerId, ownerType, true);
			for (String[] vip : vips) {
				if (seeded >= 20) {
					break;
				}
				String name = vip[0] != null && !vip[0].isBlank() ? vip[0].trim() : vip[1];
				if (name == null || name.isBlank()) {
					continue;
				}
				List<String> aliases = vip[1] != null && !vip[1].isBlank() ? List.of(vip[1].trim()) : List.of();
				String summary = vip[2] != null && !vip[2].isBlank() ? "VIP - " + vip[2].trim() : "VIP";
				Entity e = touch(ownerId, ownerType, PERSON, name, aliases, summary, Map.of("vip", true));
				if (e != null && !e.confirmed()) {
					CollaborationDbUtils.update(
							"UPDATE COLLAB_ENTITY SET CONFIRMED = ?, INTERACTION_SCORE = ?, UPDATED_AT = ?"
									+ OWNED + " AND ENTITY_ID = ?",
							true, Math.max(e.interactionScore(), 70), CollaborationDbUtils.now(), ownerId, ownerType,
							e.id());
					seeded++;
				}
			}
		} catch (RuntimeException e) {
			classLogger.warn("Could not seed working entity map from onboarding: {}", e.getMessage());
		}
		return seeded;
	}

	/**
	 * Bounded Working Entity Map block for root Collaboration chats and routines ({@code <= 1,200} chars).
	 * Prioritizes entities matching the current prompt/chat plus top core entities by score.
	 */
	public static String promptBlock(User user, Room room, Set<String> matchedEntityIds) {
		if (user == null || CollaborationRunMode.of(room) == null) {
			return null;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			if (!BrainProfileUtils.usesMemory(owner.getValue0(), owner.getValue1())) {
				return null;
			}
			List<Entity> active = load(owner.getValue0(), owner.getValue1(), Set.of(ACTIVE));
			if (active.isEmpty()) {
				return null;
			}
			Set<String> matched = matchedEntityIds == null ? Set.of() : matchedEntityIds;
			List<Entity> matchedList = active.stream().filter(e -> matched.contains(e.id()))
					.sorted(Comparator.comparing(Entity::confirmed, Comparator.reverseOrder())
							.thenComparing(Entity::interactionScore, Comparator.reverseOrder()))
					.toList();
			List<Entity> coreList = active.stream().filter(e -> !matched.contains(e.id()))
					.sorted(Comparator.comparing(Entity::confirmed, Comparator.reverseOrder())
							.thenComparing(Entity::interactionScore, Comparator.reverseOrder())
							.thenComparing(Entity::lastSeenAt, Comparator.nullsLast(Comparator.reverseOrder())))
					.limit(CORE_ENTITY_SLOTS).toList();
			List<Entity> ordered = new ArrayList<>(matchedList);
			ordered.addAll(coreList);
			if (ordered.isEmpty()) {
				return null;
			}
			StringBuilder out = new StringBuilder(
					"## Working Entity Map\nRecurring people, workstreams, source locations, and acronyms observed "
							+ "in the owner's work. Use these to disambiguate names and pick the right tool/folder "
							+ "first; verify current status live.");
			int count = 0;
			for (Entity e : ordered) {
				if (count >= MAX_PROMPT_ITEMS) {
					break;
				}
				String line = formatLine(e);
				if (out.length() + line.length() + 1 > MAX_PROMPT_CHARS) {
					break;
				}
				out.append('\n').append(line);
				count++;
			}
			return count == 0 ? null : out.toString();
		} catch (RuntimeException e) {
			classLogger.warn("Could not build working entity map block: {}", e.getMessage());
			return null;
		}
	}

	private static String formatLine(Entity e) {
		StringBuilder sb = new StringBuilder("- [").append(e.type()).append("] ").append(e.canonicalName());
		if (!e.aliases().isEmpty()) {
			sb.append(" (aka ").append(String.join(", ", e.aliases().subList(0, Math.min(3, e.aliases().size()))))
					.append(")");
		}
		if (e.summary() != null && !e.summary().isBlank()) {
			sb.append(": ").append(e.summary());
		}
		if (!e.anchors().isEmpty()) {
			List<String> parts = new ArrayList<>();
			e.anchors().forEach((k, v) -> {
				if (parts.size() < 2) {
					parts.add(k + "=" + clip(String.valueOf(v), 60));
				}
			});
			if (!parts.isEmpty()) {
				sb.append(" [").append(String.join("; ", parts)).append("]");
			}
		}
		return sb.toString();
	}

	// ---- internal helpers ----

	static List<Entity> load(String ownerId, String ownerType, Collection<String> states) {
		if (states == null || states.isEmpty()) {
			return List.of();
		}
		List<Object> params = new ArrayList<>();
		params.add(ownerId);
		params.add(ownerType);
		params.addAll(states);
		return CollaborationDbUtils.query("SELECT " + COLUMNS + " FROM COLLAB_ENTITY" + OWNED + " AND STATE IN ("
				+ CollaborationDbUtils.placeholders(states.size()) + ") ORDER BY INTERACTION_SCORE DESC, ENTITY_ID",
				CollaborationEntityUtils::mapRow, params.toArray());
	}

	static Entity find(String ownerId, String ownerType, String entityId) {
		return CollaborationDbUtils.queryOne(
				"SELECT " + COLUMNS + " FROM COLLAB_ENTITY" + OWNED + " AND ENTITY_ID = ?",
				CollaborationEntityUtils::mapRow, ownerId, ownerType, entityId);
	}

	private static void insert(String ownerId, String ownerType, Entity e) {
		CollaborationDbUtils.update(
				"INSERT INTO COLLAB_ENTITY (OWNER_ID, OWNER_TYPE, " + COLUMNS + ") VALUES (?, ?, "
						+ CollaborationDbUtils.placeholders(COLUMN_COUNT) + ")",
				ownerId, ownerType, e.id(), e.type(), e.canonicalName(), e.nameNorm(),
				CollaborationDbUtils.toJson(e.aliases()), e.summary(), CollaborationDbUtils.toJson(e.anchors()),
				e.state(), e.confirmed(), e.hitCount(), e.interactionScore(), e.lastSeenAt(), e.createdAt(),
				e.updatedAt());
	}

	private static Entity mapRow(ResultSet rs) throws SQLException {
		List<String> aliases = new ArrayList<>();
		String rawAliases = CollaborationDbUtils.getString(rs, "ALIASES_JSON");
		if (rawAliases != null && !rawAliases.isBlank()) {
			for (Object o : CollaborationDbUtils.parseList(rawAliases)) {
				if (o != null && !String.valueOf(o).isBlank()) {
					aliases.add(String.valueOf(o).trim());
				}
			}
		}
		Map<String, Object> anchors = CollaborationDbUtils.parseMap(CollaborationDbUtils.getString(rs, "ANCHORS_JSON"));
		Integer hits = CollaborationDbUtils.getInteger(rs, "HIT_COUNT");
		Integer score = CollaborationDbUtils.getInteger(rs, "INTERACTION_SCORE");
		return new Entity(CollaborationDbUtils.getString(rs, "ENTITY_ID"),
				CollaborationDbUtils.getString(rs, "ENTITY_TYPE"),
				CollaborationDbUtils.getString(rs, "CANONICAL_NAME"), CollaborationDbUtils.getString(rs, "NAME_NORM"),
				aliases, CollaborationDbUtils.getString(rs, "SUMMARY"), anchors,
				CollaborationDbUtils.getString(rs, "STATE"),
				Boolean.TRUE.equals(CollaborationDbUtils.getBoolean(rs, "CONFIRMED")), hits == null ? 1 : hits,
				score == null ? 10 : score, rs.getTimestamp("LAST_SEEN_AT"), rs.getTimestamp("CREATED_AT"),
				rs.getTimestamp("UPDATED_AT"));
	}

	public static Map<String, Object> toMap(Entity e) {
		if (e == null) {
			return null;
		}
		Map<String, Object> m = new LinkedHashMap<>();
		m.put("id", e.id());
		m.put("type", e.type());
		m.put("name", e.canonicalName());
		m.put("aliases", e.aliases());
		m.put("summary", e.summary());
		m.put("anchors", e.anchors());
		m.put("state", e.state());
		m.put("confirmed", e.confirmed());
		m.put("hitCount", e.hitCount());
		m.put("interactionScore", e.interactionScore());
		m.put("lastSeenAt", CollaborationDbUtils.toIso(e.lastSeenAt()));
		m.put("createdAt", CollaborationDbUtils.toIso(e.createdAt()));
		m.put("updatedAt", CollaborationDbUtils.toIso(e.updatedAt()));
		return m;
	}

	static int computeScore(int hitCount, Timestamp lastSeen, Timestamp now) {
		double days = 0.0;
		if (lastSeen != null && now != null && now.after(lastSeen)) {
			days = (double) ChronoUnit.HOURS.between(lastSeen.toInstant(), now.toInstant()) / 24.0;
		}
		double decay = Math.pow(0.5, days / HALF_LIFE_DAYS);
		double raw = Math.log1p(Math.max(1, hitCount)) * 30.0 * decay;
		return Math.max(1, Math.min(100, (int) Math.round(raw)));
	}

	private static Entity findMatching(List<Entity> all, String type, String nameNorm, Collection<String> aliases) {
		Set<String> lookup = new LinkedHashSet<>();
		lookup.add(nameNorm);
		if (aliases != null) {
			for (String a : aliases) {
				String n = norm(a);
				if (n.length() >= 3) {
					lookup.add(n);
				}
			}
		}
		for (Entity e : all) {
			if (!type.equals(e.type())) {
				continue;
			}
			if (lookup.contains(e.nameNorm())) {
				return e;
			}
			for (String a : e.aliases()) {
				if (lookup.contains(norm(a))) {
					return e;
				}
			}
		}
		return null;
	}

	private static boolean isExcludedPerson(String ownerId, String ownerType, String name, Collection<String> aliases) {
		try {
			List<BrainRulesGate.Rule> rules = BrainRulesGate.activeRules(ownerId, ownerType);
			List<String> candidates = new ArrayList<>();
			candidates.add(name);
			if (aliases != null) {
				candidates.addAll(aliases);
			}
			for (String c : candidates) {
				if (c != null && c.contains("@")
						&& BrainRulesGate.neverRule(rules, BrainRulesGate.norm(c), null, null) != null) {
					return true;
				}
			}
		} catch (RuntimeException ignored) {
		}
		return false;
	}

	private static boolean containsTerm(String paddedLowerText, String termNorm) {
		if (termNorm == null || termNorm.length() < 2) {
			return false;
		}
		return paddedLowerText.contains(" " + termNorm + " ");
	}

	private static void addAliases(Set<String> target, Collection<String> incoming, String canonical) {
		if (incoming == null) {
			return;
		}
		String canonNorm = norm(canonical);
		for (String a : incoming) {
			if (a == null) {
				continue;
			}
			String clean = clip(a.replaceAll("\\s+", " ").trim(), 120);
			if (clean.length() >= 2 && !norm(clean).equals(canonNorm) && !BrainMemoryUtils.looksSecret(clean)) {
				target.add(clean);
			}
		}
	}

	private static List<String> capList(Collection<String> items, int max) {
		List<String> list = new ArrayList<>(items);
		return list.size() <= max ? list : list.subList(0, max);
	}

	private static String check(Set<String> allowed, String value, String field) {
		if (value == null || !allowed.contains(value)) {
			throw new IllegalArgumentException(field + " must be one of " + allowed);
		}
		return value;
	}

	private static String cleanRequired(Object value, String field) {
		String s = trimToNull(value);
		if (s == null) {
			throw new IllegalArgumentException(field + " is required");
		}
		return s;
	}

	private static String trimToNull(Object value) {
		String s = CollaborationDbUtils.asString(value);
		return s == null || s.isBlank() ? null : s.trim();
	}

	private static String norm(Object value) {
		String s = trimToNull(value);
		return s == null ? "" : s.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
	}

	private static String clip(String s, int max) {
		if (s == null) {
			return null;
		}
		return s.length() <= max ? s : s.substring(0, max);
	}

	private static String newId() {
		return "ent-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
	}
}
