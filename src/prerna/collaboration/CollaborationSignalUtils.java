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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

import prerna.auth.User;

/**
 * Passive, zero-LLM behavioral signal log ({@code COLLAB_SIGNAL}) feeding periodic
 * self-learning consolidation. Captures draft-vs-sent email edit deltas, tool approval
 * rejections, entity hits, tool retry/miss routing patterns, and repeated multi-step
 * workflow signatures. All methods are best-effort and never fail the calling turn.
 */
public final class CollaborationSignalUtils {

	private static final Logger classLogger = LogManager.getLogger(CollaborationSignalUtils.class);

	public static final String DRAFT_EDIT_DELTA = "draft_edit_delta";
	public static final String APPROVAL_REJECTED = "approval_rejected";
	public static final String ENTITY_HIT = "entity_hit";
	public static final String TOOL_RETRY_OR_MISS = "tool_retry_or_miss";
	public static final String WORKFLOW_PATTERN = "workflow_pattern";
	public static final String MEMORY_UTILITY = "memory_utility";

	public static final int MAX_SIGNALS_PER_OWNER = 500;
	public static final int SIGNAL_TTL_DAYS = 30;
	static final int MAX_DIFF_CHARS = 1200;
	private static final int MAX_DRAFT_CACHE = 500;
	private static final long DRAFT_CACHE_TTL_MS = 24L * 60L * 60L * 1000L;

	private static final String OWNED = " WHERE OWNER_ID = ? AND OWNER_TYPE = ?";

	// In-memory snapshot of recently composed drafts so WorkSendEmail can diff against
	// what the owner actually edited and sent.
	private static final Cache<DraftKey, DraftSnapshot> DRAFT_CACHE = Caffeine.newBuilder()
			.maximumSize(MAX_DRAFT_CACHE).expireAfterWrite(java.time.Duration.ofMillis(DRAFT_CACHE_TTL_MS))
			.scheduler(com.github.benmanes.caffeine.cache.Scheduler.systemScheduler()).build();

	private record DraftKey(String ownerId, String ownerType, boolean email, String id) {
	}

	private CollaborationSignalUtils() {
	}

	public record Signal(String id, String kind, String roomId, String fingerprint, Map<String, Object> payload,
			boolean processed, Timestamp createdAt) {
	}

	record DraftSnapshot(String ownerId, String ownerType, String roomId, String openEmailId, String to, String cc,
			String subject, String body, long capturedAtMs) {
	}

	// ---- draft-vs-sent delta ----

	/** Snapshots an email authored by ComposeEmail so a subsequent SendEmail can compute the edit delta. */
	public static void snapshotComposedDraft(User user, String roomId, String openEmailId, String to, String cc,
			String subject, String body) {
		if (user == null || body == null || body.isBlank()) {
			return;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			if (!BrainProfileUtils.learnsMemory(owner.getValue0(), owner.getValue1())) {
				return;
			}
			long now = System.currentTimeMillis();
			DraftSnapshot snap = new DraftSnapshot(owner.getValue0(), owner.getValue1(), roomId, openEmailId,
					safeText(to, 200), safeText(cc, 200), safeText(subject, 200), safeText(body, 2000), now);
			synchronized (DRAFT_CACHE) {
				for (DraftKey key : keys(snap)) {
					DRAFT_CACHE.put(key, snap);
				}
			}
		} catch (RuntimeException e) {
			classLogger.debug("Could not snapshot composed draft: {}", e.getMessage());
		}
	}

	/**
	 * Compares the final email sent via WorkSendEmail against the composed draft snapshot.
	 * Records a {@code draft_edit_delta} signal only when the owner made meaningful edits.
	 */
	public static void recordDraftSentDelta(User user, String roomId, String openEmailId, String finalTo,
			String finalCc, String finalSubject, String finalBody) {
		if (user == null || finalBody == null || finalBody.isBlank()) {
			return;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			DraftSnapshot before = lookup(owner, roomId, openEmailId, true);
			if (before == null) {
				return;
			}
			Map<String, Object> delta = computeDraftDelta(before.body(), finalBody, before.to(), finalTo, before.cc(),
					finalCc, before.subject(), finalSubject);
			if (delta == null) {
				return;
			}
			delta.put("audience", inferAudience(user, owner.getValue0(), owner.getValue1(), finalTo, finalCc));
			String fingerprint = DRAFT_EDIT_DELTA + ":" + delta.get("direction") + ":" + delta.get("greetingChanged")
					+ ":" + delta.get("signOffChanged") + ":" + delta.get("recipientsChanged");
			record(owner.getValue0(), owner.getValue1(), DRAFT_EDIT_DELTA, roomId, fingerprint, delta);
		} catch (RuntimeException e) {
			classLogger.debug("Could not record draft edit delta: {}", e.getMessage());
		}
	}

	/** Pure deterministic diff between drafted and sent text; null if edits were trivial or secret-bearing. */
	static Map<String, Object> computeDraftDelta(String beforeBody, String afterBody, String beforeTo, String afterTo,
			String beforeCc, String afterCc, String beforeSubject, String afterSubject) {
		String b = normalizeBody(beforeBody);
		String a = normalizeBody(afterBody);
		if (b.isEmpty() || a.isEmpty() || b.equals(a)) {
			return null;
		}
		if (BrainMemoryUtils.looksSecret(a) || BrainMemoryUtils.looksSecret(b)) {
			return null;
		}
		int wordsBefore = countWords(b);
		int wordsAfter = countWords(a);
		double ratio = wordsBefore == 0 ? 1.0 : Math.round(((double) wordsAfter / wordsBefore) * 100.0) / 100.0;
		String[] bLines = b.split("\n");
		String[] aLines = a.split("\n");
		boolean greetingChanged = !firstNonBlank(bLines).equalsIgnoreCase(firstNonBlank(aLines));
		boolean signOffChanged = !signOffBlock(b).equalsIgnoreCase(signOffBlock(a));
		boolean recipientsChanged = !normRecipients(beforeTo, beforeCc).equals(normRecipients(afterTo, afterCc));
		boolean subjectChanged = beforeSubject != null && afterSubject != null
				&& !beforeSubject.trim().equalsIgnoreCase(afterSubject.trim());

		// Ignore tiny typo fixes (<5% word change and no structural change)
		if (!greetingChanged && !signOffChanged && !recipientsChanged && !subjectChanged
				&& Math.abs(wordsAfter - wordsBefore) <= 2 && Math.abs(1.0 - ratio) < 0.08) {
			return null;
		}

		String direction = ratio <= 0.8 ? "shorter" : ratio >= 1.25 ? "longer" : "reworded";
		Map<String, Object> delta = new LinkedHashMap<>();
		delta.put("wordsBefore", wordsBefore);
		delta.put("wordsAfter", wordsAfter);
		delta.put("lengthRatio", ratio);
		delta.put("direction", direction);
		delta.put("greetingChanged", greetingChanged);
		delta.put("signOffChanged", signOffChanged);
		delta.put("recipientsChanged", recipientsChanged);
		delta.put("subjectChanged", subjectChanged);
		delta.put("beforeExcerpt", clip(b, MAX_DIFF_CHARS / 2));
		delta.put("afterExcerpt", clip(a, MAX_DIFF_CHARS / 2));
		return delta;
	}

	// ---- other passive signals ----

	public static void recordApprovalRejection(User user, String roomId, String toolName, String reason) {
		if (user == null || toolName == null || toolName.isBlank()) {
			return;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("tool", toolName.trim());
			if (reason != null && !reason.isBlank() && !BrainMemoryUtils.looksSecret(reason)) {
				payload.put("reason", clip(reason.trim(), 240));
			}
			record(owner.getValue0(), owner.getValue1(), APPROVAL_REJECTED, roomId,
					APPROVAL_REJECTED + ":" + toolName.trim().toLowerCase(Locale.ROOT), payload);
		} catch (RuntimeException e) {
			classLogger.debug("Could not record approval rejection signal: {}", e.getMessage());
		}
	}

	public static void recordToolRetryOrMiss(User user, String roomId, String missedTool, String succeededTool,
			String queryHint) {
		if (user == null || missedTool == null || succeededTool == null || missedTool.equals(succeededTool)) {
			return;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("missedTool", missedTool);
			payload.put("succeededTool", succeededTool);
			if (queryHint != null && !queryHint.isBlank() && !BrainMemoryUtils.looksSecret(queryHint)) {
				payload.put("query", clip(queryHint.trim(), 120));
			}
			String fp = TOOL_RETRY_OR_MISS + ":" + missedTool + "->" + succeededTool;
			record(owner.getValue0(), owner.getValue1(), TOOL_RETRY_OR_MISS, roomId, fp, payload);
		} catch (RuntimeException e) {
			classLogger.debug("Could not record tool retry signal: {}", e.getMessage());
		}
	}

	public static void recordWorkflowPattern(User user, String roomId, List<String> toolSequence,
			String artifactType) {
		if (user == null || toolSequence == null || toolSequence.size() < 3) {
			return;
		}
		try {
			Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
			List<String> compact = collapseConsecutive(toolSequence);
			if (compact.size() < 3) {
				return;
			}
			if (compact.size() > 8) {
				compact = compact.subList(0, 8);
			}
			String sig = String.join("->", compact);
			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("sequence", compact);
			if (artifactType != null && !artifactType.isBlank()) {
				payload.put("artifact", artifactType.trim());
			}
			record(owner.getValue0(), owner.getValue1(), WORKFLOW_PATTERN, roomId, WORKFLOW_PATTERN + ":" + sig,
					payload);
		} catch (RuntimeException e) {
			classLogger.debug("Could not record workflow pattern signal: {}", e.getMessage());
		}
	}

	public static void record(String ownerId, String ownerType, String kind, String roomId, String fingerprint,
			Map<String, Object> payload) {
		if (ownerId == null || ownerType == null || kind == null || kind.isBlank()
				|| !BrainProfileUtils.learnsMemory(ownerId, ownerType)) {
			return;
		}
		String json = CollaborationDbUtils.toJson(payload == null ? Map.of() : payload);
		if (BrainMemoryUtils.looksSecret(json)) {
			return;
		}
		String id = "sig-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
		Timestamp now = CollaborationDbUtils.now();
		CollaborationDbUtils.update(
				"INSERT INTO COLLAB_SIGNAL (OWNER_ID, OWNER_TYPE, SIGNAL_ID, KIND, ROOM_ID, FINGERPRINT, PAYLOAD_JSON, "
						+ "PROCESSED, CREATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
				ownerId, ownerType, id, kind, clip(roomId, 50), clip(fingerprint, 250), json, false, now);
	}

	// ---- read & maintenance ----

	public static List<Signal> listUnprocessed(String ownerId, String ownerType, String kind, int limit) {
		StringBuilder sql = new StringBuilder(
				"SELECT SIGNAL_ID, KIND, ROOM_ID, FINGERPRINT, PAYLOAD_JSON, PROCESSED, CREATED_AT FROM COLLAB_SIGNAL"
						+ OWNED + " AND (PROCESSED IS NULL OR PROCESSED = ?)");
		List<Object> params = new ArrayList<>();
		params.add(ownerId);
		params.add(ownerType);
		params.add(false);
		if (kind != null && !kind.isBlank()) {
			sql.append(" AND KIND = ?");
			params.add(kind);
		}
		sql.append(" ORDER BY CREATED_AT DESC");
		return CollaborationDbUtils.query(CollaborationDbUtils.page(sql.toString(), Math.max(1, limit), 0),
				CollaborationSignalUtils::mapRow, params.toArray());
	}

	public static int countUnprocessed(String ownerId, String ownerType) {
		Integer n = CollaborationDbUtils.queryOne(
				"SELECT COUNT(*) FROM COLLAB_SIGNAL" + OWNED + " AND (PROCESSED IS NULL OR PROCESSED = ?)",
				rs -> rs.getInt(1), ownerId, ownerType, false);
		return n == null ? 0 : n;
	}

	public static void markProcessed(String ownerId, String ownerType, Collection<String> signalIds) {
		if (signalIds == null || signalIds.isEmpty()) {
			return;
		}
		List<Object> params = new ArrayList<>();
		params.add(true);
		params.add(ownerId);
		params.add(ownerType);
		params.addAll(signalIds);
		CollaborationDbUtils.update("UPDATE COLLAB_SIGNAL SET PROCESSED = ?" + OWNED + " AND SIGNAL_ID IN ("
				+ CollaborationDbUtils.placeholders(signalIds.size()) + ")", params.toArray());
	}

	/** Enforces 30-day TTL and max 500 rolling signals per owner. */
	public static int prune(String ownerId, String ownerType) {
		Timestamp cutoff = Timestamp.from(Instant.now().minus(SIGNAL_TTL_DAYS, ChronoUnit.DAYS));
		int removed = CollaborationDbUtils.update(
				"DELETE FROM COLLAB_SIGNAL" + OWNED + " AND CREATED_AT < ?", ownerId, ownerType, cutoff);
		List<String> keepIds = CollaborationDbUtils.query(
				CollaborationDbUtils.page(
						"SELECT SIGNAL_ID FROM COLLAB_SIGNAL" + OWNED + " ORDER BY CREATED_AT DESC",
						MAX_SIGNALS_PER_OWNER, 0),
				rs -> rs.getString("SIGNAL_ID"), ownerId, ownerType);
		if (keepIds.size() >= MAX_SIGNALS_PER_OWNER) {
			List<Object> params = new ArrayList<>();
			params.add(ownerId);
			params.add(ownerType);
			params.addAll(keepIds);
			removed += CollaborationDbUtils.update("DELETE FROM COLLAB_SIGNAL" + OWNED + " AND SIGNAL_ID NOT IN ("
					+ CollaborationDbUtils.placeholders(keepIds.size()) + ")", params.toArray());
		}
		return removed;
	}

	// ---- helpers ----

	private static Signal mapRow(ResultSet rs) throws SQLException {
		return new Signal(CollaborationDbUtils.getString(rs, "SIGNAL_ID"), CollaborationDbUtils.getString(rs, "KIND"),
				CollaborationDbUtils.getString(rs, "ROOM_ID"), CollaborationDbUtils.getString(rs, "FINGERPRINT"),
				CollaborationDbUtils.parseMap(CollaborationDbUtils.getString(rs, "PAYLOAD_JSON")),
				Boolean.TRUE.equals(CollaborationDbUtils.getBoolean(rs, "PROCESSED")), rs.getTimestamp("CREATED_AT"));
	}

	private static String inferAudience(User user, String ownerId, String ownerType, String to, String cc) {
		try {
			Map<String, Object> profile = BrainProfileUtils.getProfile(ownerId, ownerType);
			String email = profile == null ? null : CollaborationDbUtils.asString(profile.get("email"));
			String myDomain = BrainStyleLearning.domainOf(email);
			BrainOrgDomains.Org org = BrainOrgDomains.load(ownerId, ownerType, myDomain);
			Set<String> recips = normRecipients(to, cc);
			if (recips.isEmpty() || org.domains().isEmpty()) {
				return "unknown";
			}
			boolean allInternal = recips.stream().allMatch(addr -> org.isMine(BrainStyleLearning.domainOf(addr)));
			return allInternal ? "internal" : "external";
		} catch (RuntimeException e) {
			return "unknown";
		}
	}

	private static Set<String> normRecipients(String to, String cc) {
		Set<String> out = new LinkedHashSet<>();
		for (String raw : List.of(to == null ? "" : to, cc == null ? "" : cc)) {
			for (String part : raw.split("[,;]")) {
				String clean = part.trim().toLowerCase(Locale.ROOT);
				if (!clean.isEmpty()) {
					out.add(clean);
				}
			}
		}
		return out;
	}

	private static List<String> collapseConsecutive(List<String> tools) {
		List<String> out = new ArrayList<>();
		for (String t : tools) {
			if (t == null || t.isBlank()) {
				continue;
			}
			String clean = t.trim();
			if (out.isEmpty() || !out.get(out.size() - 1).equals(clean)) {
				out.add(clean);
			}
		}
		return out;
	}

	private static String normalizeBody(String text) {
		return text == null ? "" : text.replace("\r\n", "\n").trim();
	}

	private static int countWords(String text) {
		if (text.isEmpty()) {
			return 0;
		}
		return text.split("\\s+").length;
	}

	private static String firstNonBlank(String[] lines) {
		for (String l : lines) {
			if (!l.trim().isEmpty()) {
				return l.trim();
			}
		}
		return "";
	}

	private static String signOffBlock(String normalizedBody) {
		String[] paragraphs = normalizedBody.split("\\n\\s*\\n");
		if (paragraphs.length >= 2) {
			String lastPara = paragraphs[paragraphs.length - 1].trim();
			if (lastPara.length() <= 60 && lastPara.split("\n").length <= 3) {
				return lastPara;
			}
		}
		String[] lines = normalizedBody.split("\n");
		for (int i = lines.length - 1; i >= 0; i--) {
			if (!lines[i].trim().isEmpty()) {
				return lines[i].trim();
			}
		}
		return "";
	}

	private static List<DraftKey> keys(DraftSnapshot snap) {
		List<DraftKey> keys = new ArrayList<>(2);
		if (snap.openEmailId() != null && !snap.openEmailId().isBlank()) {
			keys.add(new DraftKey(snap.ownerId(), snap.ownerType(), true, snap.openEmailId().trim()));
		}
		if (snap.roomId() != null && !snap.roomId().isBlank()) {
			keys.add(new DraftKey(snap.ownerId(), snap.ownerType(), false, snap.roomId().trim()));
		}
		return keys;
	}

	public static boolean hasDraft(User user, String roomId, String emailId) {
		Pair<String, String> owner = CollaborationDbUtils.ownerOf(user);
		return lookup(owner, roomId, emailId, false) != null
				&& BrainProfileUtils.learnsMemory(owner.getValue0(), owner.getValue1());
	}

	private static DraftSnapshot lookup(Pair<String, String> owner, String roomId, String emailId, boolean consume) {
		synchronized (DRAFT_CACHE) {
			String id = owner.getValue0();
			String type = owner.getValue1();
			boolean named = emailId != null && !emailId.isBlank();
			DraftSnapshot snap = named ? DRAFT_CACHE.getIfPresent(new DraftKey(id, type, true, emailId.trim())) : null;
			if (snap == null && roomId != null && !roomId.isBlank()) {
				snap = DRAFT_CACHE.getIfPresent(new DraftKey(id, type, false, roomId.trim()));
				// A newly composed draft may not have an editor id yet.
				if (named && snap != null && snap.openEmailId() != null && !snap.openEmailId().isBlank()) {
					return null;
				}
			}
			if (consume && snap != null) {
				for (DraftKey key : keys(snap)) {
					DRAFT_CACHE.asMap().remove(key, snap);
				}
			}
			return snap;
		}
	}

	private static String safeText(String s, int max) {
		if (s == null) {
			return null;
		}
		String trimmed = s.trim();
		return trimmed.length() <= max ? trimmed : trimmed.substring(0, max);
	}

	private static String clip(String s, int max) {
		if (s == null) {
			return null;
		}
		String t = s.trim();
		return t.length() <= max ? t : t.substring(0, max);
	}
}
