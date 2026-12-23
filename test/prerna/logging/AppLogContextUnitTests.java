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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Map;

import org.apache.logging.log4j.ThreadContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Which app the lines of a thread belong to.
 */
class AppLogContextUnitTests {

	@AfterEach
	void clear() {
		ThreadContext.clearAll();
	}

	@Test
	void aThreadKeepsNoAppOnceTheRunEnds() {
		try (AppLogContext run = AppLogContext.open("orders-app", "insight-1")) {
			assertEquals("orders-app", ThreadContext.get(SemossLogUtils.APP_ID));
			assertEquals("insight-1", ThreadContext.get(SemossLogUtils.INSIGHT_ID));
		}

		assertNull(ThreadContext.get(SemossLogUtils.APP_ID));
		assertNull(ThreadContext.get(SemossLogUtils.INSIGHT_ID));
	}

	@Test
	void aRunInsideAnotherGivesTheAppBack() {
		try (AppLogContext outer = AppLogContext.open("orders-app", "insight-1")) {
			try (AppLogContext inner = AppLogContext.open("billing-app", "insight-2")) {
				assertEquals("billing-app", ThreadContext.get(SemossLogUtils.APP_ID));
			}
			assertEquals("orders-app", ThreadContext.get(SemossLogUtils.APP_ID));
			AppLogContext.switchApp("stock-app");
			assertEquals("stock-app", ThreadContext.get(SemossLogUtils.APP_ID));
		}
		assertNull(ThreadContext.get(SemossLogUtils.APP_ID));
	}

	@Test
	void switchingAppOutsideARunMarksNothing() {
		AppLogContext.switchApp("orders-app");

		assertNull(ThreadContext.get(SemossLogUtils.APP_ID));
	}

	@Test
	void theThreadThatReadsFromPythonKeepsNoApp() {
		Map<String, String> context = AppLogContext
				.withoutApp(Map.of(SemossLogUtils.APP_ID, "orders-app", SemossLogUtils.USER_ID, "jdoe"));

		assertEquals(Map.of(SemossLogUtils.USER_ID, "jdoe"), context);
		assertEquals(Map.of(), AppLogContext.withoutApp(null));
	}
}
