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
package prerna.logging;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Counts, on this server, how often each app is called, how long it takes and who
 * uses it. {@link AppUsageAppender} stores the counts once a minute and starts
 * them again at zero, so the counts of every server can be added up.
 *
 * <p>
 * Times are counted in ranges and not averaged: ranges of several servers add up,
 * and averages or percentiles do not.
 * </p>
 */
public final class AppUsage {

	/** The upper end of each range of times, in milliseconds; the last has none */
	public static final int[] RANGES_MS = { 100, 300, 1_000, 3_000, 10_000, 30_000 };

	private static final Map<String, Counts> COUNTS = new ConcurrentHashMap<>();
	private static final Map<AppUser, Boolean> NEW_USERS = new ConcurrentHashMap<>();
	private static final Set<AppUser> SEEN_USERS = ConcurrentHashMap.newKeySet();
	private static volatile long seenDay;

	private AppUsage() {

	}

	/**
	 * What one app did on this server since the counts were last taken.
	 *
	 * @param projectId  the app
	 * @param calls      how many calls it had
	 * @param errors     how many of them failed
	 * @param durationMs how long they took together
	 * @param byRange    how many took up to each of {@link AppUsage#RANGES_MS}, and
	 *                   how many took longer than the last
	 */
	public record AppCounts(String projectId, long calls, long errors, long durationMs, long[] byRange) {
	}

	/**
	 * A person who used an app on a day.
	 *
	 * @param projectId the app
	 * @param day       the day, in days since 1970 in UTC
	 * @param userId    the person's login id
	 * @param userType  the login's type
	 */
	public record AppUser(String projectId, long day, String userId, String userType) {
	}

	private static final class Counts {
		private final LongAdder calls = new LongAdder();
		private final LongAdder errors = new LongAdder();
		private final LongAdder durationMs = new LongAdder();
		private final LongAdder[] byRange = new LongAdder[RANGES_MS.length + 1];

		Counts() {
			for (int range = 0; range < this.byRange.length; range++) {
				this.byRange[range] = new LongAdder();
			}
		}
	}

	/**
	 * Counts one call to an app.
	 *
	 * @param projectId  the app
	 * @param userId     the login id of the person who made it, or null
	 * @param userType   that login's type, or null
	 * @param durationMs how long it took
	 * @param failed     whether it ended in an error
	 */
	public static void record(String projectId, String userId, String userType, long durationMs, boolean failed) {
		Counts counts = COUNTS.computeIfAbsent(projectId, id -> new Counts());
		counts.durationMs.add(durationMs);
		counts.byRange[range(durationMs)].increment();
		if (failed) {
			counts.errors.increment();
		}
		counts.calls.increment();

		if (userId != null) {
			long day = TimeUnit.MILLISECONDS.toDays(System.currentTimeMillis());
			if (day != seenDay) {
				seenDay = day;
				SEEN_USERS.clear();
			}
			AppUser user = new AppUser(projectId, day, userId, userType);
			if (SEEN_USERS.add(user)) {
				NEW_USERS.put(user, true);
			}
		}
	}

	private static int range(long durationMs) {
		int range = 0;
		while (range < RANGES_MS.length && durationMs > RANGES_MS[range]) {
			range++;
		}
		return range;
	}

	/**
	 * Takes the counts of every app that was called since they were last taken.
	 *
	 * @return the counts
	 */
	static List<AppCounts> takeCounts() {
		List<AppCounts> taken = new ArrayList<>();
		COUNTS.forEach((projectId, counts) -> {
			long calls = counts.calls.sumThenReset();
			if (calls > 0) {
				long[] byRange = new long[counts.byRange.length];
				for (int range = 0; range < byRange.length; range++) {
					byRange[range] = counts.byRange[range].sumThenReset();
				}
				taken.add(new AppCounts(projectId, calls, counts.errors.sumThenReset(),
						counts.durationMs.sumThenReset(), byRange));
			}
		});
		return taken;
	}

	/**
	 * Takes the people who used an app for the first time today on this server.
	 *
	 * @return the people
	 */
	static List<AppUser> takeNewUsers() {
		List<AppUser> taken = new ArrayList<>(NEW_USERS.keySet());
		taken.forEach(NEW_USERS::remove);
		return taken;
	}
}
