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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.impl.ContextDataFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

import prerna.reactor.LogMessage;
import prerna.util.Constants;

/**
 * Which lines APP_LOGS keeps, and what a row holds.
 */
class AppLogsAppenderUnitTests {

	@Test
	void whatAnAppsPythonPrintsIsKept() {
		assertTrue(AppLogsAppender.isAppLine(event(Constants.PY_LOGGER_NAME, Level.INFO, "loaded", null, "app-1")));
	}

	@Test
	void theLogMessagePixelIsKept() {
		assertTrue(AppLogsAppender
				.isAppLine(event(LogMessage.class.getName(), Level.INFO, "clicked", null, "app-1")));
	}

	@Test
	void ofThePlatformsOwnLinesOnlyErrorsAreKept() {
		assertFalse(AppLogsAppender.isAppLine(event("prerna.om.Insight", Level.WARN, "slow query", null, "app-1")));
		assertTrue(AppLogsAppender.isAppLine(event("prerna.om.Insight", Level.ERROR, "failed", null, "app-1")));
	}

	@Test
	void aLineLoggedForNoAppIsNotKept() {
		assertFalse(AppLogsAppender.isAppLine(event(Constants.PY_LOGGER_NAME, Level.ERROR, "boom", null, null)));
	}

	@Test
	void aRowNamesTheAppTheServerAndTheTimeInUtc() {
		List<Object> values = row(event(Constants.PY_LOGGER_NAME, Level.INFO, "loaded", null, "app-1"));

		assertTrue(values.containsAll(List.of("app-1", ServerName.get(), "INFO", "PYTHON", "loaded")),
				values.toString());
		assertTrue(values.contains(Timestamp.valueOf(LocalDateTime.of(1970, 1, 2, 0, 0))), values.toString());
	}

	@Test
	void aLongMessageAndTheStackTraceGoToTheDetails() {
		String message = "x".repeat(AppLogsAppender.MESSAGE_LENGTH + 1);

		List<Object> values = row(
				event(Constants.PY_LOGGER_NAME, Level.ERROR, message, new IllegalStateException("no stock"), "app-1"));

		assertTrue(
				values.stream()
						.anyMatch(value -> value instanceof String text && text.startsWith(message + "\n")
								&& text.contains("IllegalStateException: no stock")),
				values.toString());
	}

	@Test
	void anErrorOfThePlatformLeavesOutWhatThePersonTyped() {
		List<Object> values = row(event("prerna.om.Insight", Level.ERROR, "Failed pixel: Ask(\"my salary\")",
				new IllegalStateException("no stock"), "app-1"));

		assertTrue(values.contains("java.lang.IllegalStateException: no stock"), values.toString());
		assertFalse(values.toString().contains("my salary"), values.toString());
	}

	@Test
	void secretsAreMasked() {
		List<Object> values = row(event(Constants.PY_LOGGER_NAME, Level.INFO, "password=abc123", null, "app-1"));

		assertTrue(values.contains("password=" + Constants.SENSITIVE_INFO_MASK), values.toString());
	}

	@Test
	void aLineForAnotherLogSystemIsOneLineOfJson() {
		String line = appender().json(event(Constants.PY_LOGGER_NAME, Level.INFO, "one\ntwo", null, "app-1"));

		assertFalse(line.contains("\n"), line);
		assertTrue(line.startsWith("{\"log\":\"APP_LOGS\",\"PROJECT_ID\":\"app-1\""), line);
		assertTrue(line.contains("\"MESSAGE\":\"one\\ntwo\""), line);
	}

	@Test
	void askingForALevelIncludesTheOnesAboveIt() {
		assertEquals(List.of("ERROR", "FATAL"), GetAppLogsReactor.levelsFrom("error"));
		assertEquals(List.of(), GetAppLogsReactor.levelsFrom(null));
	}

	private static List<Object> row(LogEvent event) {
		return Arrays.asList(appender().columnValues(event));
	}

	private static AppLogsAppender appender() {
		return AppLogsAppender.createAppender("app-logs-test", null, null, true, 10, 1_000, 100, 1, 100);
	}

	private static LogEvent event(String logger, Level level, String message, Throwable thrown, String appId) {
		return Log4jLogEvent.newBuilder().setLoggerName(logger).setLevel(level).setMessage(new SimpleMessage(message))
				.setThrown(thrown).setTimeMillis(86_400_000)
				.setContextData(ContextDataFactory
						.createContextData(appId == null ? Map.of() : Map.of(SemossLogUtils.APP_ID, appId)))
				.build();
	}
}
