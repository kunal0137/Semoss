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

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.javatuples.Pair;

import prerna.auth.AccessPermissionEnum;
import prerna.auth.User;
import prerna.auth.utils.SecurityProjectUtils;
import prerna.engine.logging.AppLogStore;
import prerna.engine.logging.AppLogsDbUtils;
import prerna.engine.logging.AppLogsDbUtils.AppLogFilter;
import prerna.engine.logging.AppLogsDbUtils.AppLogLine;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.PixelOperationType;
import prerna.sablecc2.om.ReactorKeysEnum;
import prerna.sablecc2.om.nounmeta.NounMetadata;
import prerna.util.ValueUtils;

/**
 * Returns the log lines of an app, from every server that ran it. An owner reads
 * every line. An editor reads the lines of their own requests. Nobody else reads
 * any, since a line can hold what another person typed.
 */
public class GetAppLogsReactor extends AbstractReactor {

	private static final String LEVEL_KEY = "level";
	private static final String SOURCE_KEY = "source";
	private static final String POD_KEY = "pod";
	private static final String REQUEST_ID_KEY = SemossLogUtils.REQUEST_ID;
	private static final String USER_ID_KEY = SemossLogUtils.USER_ID;
	private static final String USER_TYPE_KEY = SemossLogUtils.USER_TYPE;

	private static final int DEFAULT_LIMIT = 200;
	private static final int MAX_LIMIT = 1_000;
	private static final Duration DEFAULT_RANGE = Duration.ofDays(1);

	/**
	 * What the reactor returns.
	 *
	 * @param lines       the lines, newest first
	 * @param lowestLevel the lowest level that can be read here; lines below it are
	 *                    only in the instance's own log system
	 */
	public record AppLogPage(List<AppLogLine> lines, String lowestLevel) {
	}

	public GetAppLogsReactor() {
		this.keysToGet = new String[] { ReactorKeysEnum.PROJECT.getKey(), LEVEL_KEY, SOURCE_KEY, POD_KEY,
				ReactorKeysEnum.SEARCH.getKey(), REQUEST_ID_KEY, USER_ID_KEY, USER_TYPE_KEY,
				ReactorKeysEnum.START_DATE.getKey(), ReactorKeysEnum.END_DATE.getKey(), ReactorKeysEnum.LIMIT.getKey(),
				ReactorKeysEnum.OFFSET.getKey() };
		this.keyRequired = new int[] { 1, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		if (!AppLogsDbUtils.isEnabled()) {
			throw new IllegalArgumentException("App logs have not been enabled on this instance");
		}
		organizeKeys();
		String projectId = value(ReactorKeysEnum.PROJECT.getKey());
		if (projectId == null) {
			throw new IllegalArgumentException("Must provide the app's project id");
		}

		User user = this.insight.getUser();
		AccessPermissionEnum permission = SecurityProjectUtils.getCurrentUserProjectLevel(user, projectId);
		if (permission != AccessPermissionEnum.OWNER && permission != AccessPermissionEnum.EDIT) {
			throw new IllegalArgumentException(
					"Project id '" + projectId + "' does not exist or user does not have access to its logs");
		}
		String userId = value(USER_ID_KEY);
		String userType = value(USER_TYPE_KEY);
		if (permission != AccessPermissionEnum.OWNER) {
			Pair<String, String> login = User.getPrimaryUserIdAndTypePair(user);
			userId = login.getValue0();
			userType = login.getValue1();
		}

		Instant end = instant(ReactorKeysEnum.END_DATE.getKey());
		Instant start = instant(ReactorKeysEnum.START_DATE.getKey());
		if (start == null) {
			start = (end == null ? Instant.now() : end).minus(DEFAULT_RANGE);
		}
		int limit = Math.clamp(number(ReactorKeysEnum.LIMIT.getKey(), DEFAULT_LIMIT), 1, MAX_LIMIT);
		int offset = Math.max(0, number(ReactorKeysEnum.OFFSET.getKey(), 0));

		AppLogFilter filter = new AppLogFilter(projectId, start, end, levelsFrom(value(LEVEL_KEY)), value(SOURCE_KEY),
				value(POD_KEY), value(REQUEST_ID_KEY), userId, userType, value(ReactorKeysEnum.SEARCH.getKey()));
		try {
			AppLogStore store = AppLogStore.current();
			return new NounMetadata(
					new AppLogPage(store.read(filter, limit, offset), store.lowestReadableLevel().toString()),
					PixelDataType.CUSTOM_DATA_STRUCTURE, PixelOperationType.LOGGING_DATA);
		} catch (Exception e) {
			throw new IllegalArgumentException("Could not read the logs of this app", e);
		}
	}

	/**
	 * The levels to show for the lowest level asked for.
	 *
	 * @param lowest INFO, WARN or ERROR, or null for every level
	 * @return that level and the ones above it, or an empty list for all
	 */
	static List<String> levelsFrom(String lowest) {
		if (lowest == null) {
			return List.of();
		}
		return switch (lowest.toUpperCase()) {
		case "INFO" -> List.of();
		case "WARN" -> List.of("WARN", "ERROR", "FATAL");
		case "ERROR" -> List.of("ERROR", "FATAL");
		default -> throw new IllegalArgumentException("Level must be INFO, WARN or ERROR");
		};
	}

	private String value(String key) {
		return ValueUtils.trimToNull(this.keyValue.get(key));
	}

	private Instant instant(String key) {
		String text = value(key);
		return text == null ? null : Instant.parse(text);
	}

	private int number(String key, int defaultValue) {
		String text = value(key);
		return text == null ? defaultValue : Integer.parseInt(text);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Returns the log lines of an app from every server that ran it, newest first. Owners read "
						+ "every line, and editors read the lines of their own requests.")
				.key(ReactorKeysEnum.PROJECT, "The app's project id")
				.key(LEVEL_KEY, "The lowest level to return: INFO, WARN or ERROR. Defaults to INFO")
				.key(SOURCE_KEY, "Where the lines came from: PYTHON, JAVA, PIXEL or PLATFORM. Defaults to all")
				.key(POD_KEY, "The server that logged the lines. Defaults to every server")
				.key(ReactorKeysEnum.SEARCH, "Text the message holds, in any case")
				.key(REQUEST_ID_KEY, "The request the lines were logged in")
				.key(USER_ID_KEY, "The id of the person whose requests to read. Only an owner can set it")
				.key(USER_TYPE_KEY, "The login type of that person")
				.key(ReactorKeysEnum.START_DATE, "The earliest time, such as 2026-01-31T14:00:00Z. Defaults to a day "
						+ "before the latest time")
				.key(ReactorKeysEnum.END_DATE, "The latest time, such as 2026-01-31T15:00:00Z. Defaults to now")
				.key(ReactorKeysEnum.LIMIT, "The most lines to return, up to 1000. Defaults to 200")
				.key(ReactorKeysEnum.OFFSET, "How many of the newest lines to skip. Defaults to 0")
				.output(AppLogPage.class, "The lines, each with its time, level, source, message, server and request, and "
						+ "the lowest level that can be read");
	}
}
