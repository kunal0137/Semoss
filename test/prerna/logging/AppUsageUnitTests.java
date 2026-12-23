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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import prerna.logging.AppUsage.AppCounts;
import prerna.logging.AppUsage.AppUser;

/**
 * What a server counts about the apps it runs.
 */
class AppUsageUnitTests {

	@BeforeEach
	void startAtZero() {
		AppUsage.takeCounts();
		AppUsage.takeNewUsers();
	}

	@Test
	void callsAreCountedByAppAndByHowLongTheyTook() {
		AppUsage.record("orders", "jdoe", "NATIVE", 100, false);
		AppUsage.record("orders", "jdoe", "NATIVE", 101, true);
		AppUsage.record("orders", "jdoe", "NATIVE", 60_000, false);

		AppCounts counts = AppUsage.takeCounts().get(0);

		assertEquals("orders", counts.projectId());
		assertEquals(3, counts.calls());
		assertEquals(1, counts.errors());
		assertEquals(60_201, counts.durationMs());
		assertArrayEquals(new long[] { 1, 1, 0, 0, 0, 0, 1 }, counts.byRange());
	}

	@Test
	void takingTheCountsStartsThemAgainAtZero() {
		AppUsage.record("orders", null, null, 5, false);

		assertEquals(1, AppUsage.takeCounts().size());
		assertTrue(AppUsage.takeCounts().isEmpty());
	}

	@Test
	void aPersonIsTakenOncePerAppAndLoginType() {
		String app = "people-" + System.nanoTime();
		AppUsage.record(app, "jdoe", "NATIVE", 5, false);
		AppUsage.record(app, "jdoe", "NATIVE", 5, false);
		AppUsage.record(app, "jdoe", "MICROSOFT", 5, false);

		List<AppUser> users = AppUsage.takeNewUsers();
		AppUsage.record(app, "jdoe", "NATIVE", 5, false);

		assertEquals(2, users.size());
		assertTrue(AppUsage.takeNewUsers().isEmpty());
	}
}
