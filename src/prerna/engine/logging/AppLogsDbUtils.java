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
package prerna.engine.logging;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import prerna.engine.api.IRDBMSEngine;
import prerna.logging.AppLogsAppender;
import prerna.util.Constants;
import prerna.util.QueryExecutionUtility;
import prerna.util.SystemEngineRegistry;
import prerna.util.Utility;
import prerna.util.ValueUtils;

/**
 * Reads and cleans up {@code APP_LOGS}, the table every server stores the log
 * lines of apps in.
 */
public class AppLogsDbUtils {

	private static final Logger classLogger = LogManager.getLogger(AppLogsDbUtils.class);

	/** How long rows are kept when APP_LOGS_RETENTION_DAYS is not set */
	private static final int DEFAULT_RETENTION_DAYS = 14;
	private static final int DEFAULT_USAGE_RETENTION_DAYS = 30;
	/** How many days usage is kept by the minute, before it is added up by the hour */
	private static final int KEEP_MINUTES_DAYS = 2;
	/** Used when a setting is not a number, so a mistyped one deletes nothing */
	private static final int KEEP_ALL_DAYS = 36_500;
	private static final Duration CLEANUP_INTERVAL = Duration.ofHours(6);
	/** How much time one delete covers, so no delete holds many rows */
	private static final Duration DELETE_STEP = Duration.ofHours(1);

	private AppLogsDbUtils() {

	}

	/**
	 * One stored line.
	 *
	 * @param id        the line's own id
	 * @param timestamp when it was logged, as ISO text in UTC
	 * @param level     its level, such as INFO
	 * @param source    where it came from: PYTHON, JAVA, PIXEL or PLATFORM
	 * @param logger    the logger's name
	 * @param message   the text, up to {@value AppLogsAppender#MESSAGE_LENGTH}
	 *                  characters
	 * @param details   the whole text of a longer message and the stack trace, or
	 *                  null
	 * @param pod       the server that logged it
	 * @param requestId the request it was logged in
	 * @param insightId the insight it was logged in
	 * @param userId    the person whose request it was
	 * @param userType  that person's login type
	 */
	public record AppLogLine(String id, String timestamp, String level, String source, String logger, String message,
			String details, String pod, String requestId, String insightId, String userId, String userType) {
	}

	/**
	 * Which of an app's lines to read. Every value but the app is optional, and null
	 * matches every line.
	 *
	 * @param projectId  the app
	 * @param start      the earliest time
	 * @param end        the latest time
	 * @param levels     the levels, or an empty list for all
	 * @param source     where the line came from
	 * @param pod        the server that logged it
	 * @param requestId  the request
	 * @param userId     the person whose request it was
	 * @param userType   that person's login type, or null to match the id under any
	 * @param searchTerm text the message holds, in any case
	 */
	public record AppLogFilter(String projectId, Instant start, Instant end, List<String> levels, String source,
			String pod, String requestId, String userId, String userType, String searchTerm) {
	}

	/**
	 * Whether the lines of apps are stored on this server.
	 *
	 * @return true when both the audit logs database and app logs are on
	 */
	public static boolean isEnabled() {
		return Boolean.parseBoolean(Utility.getDIHelperProperty(Constants.APP_LOGS_ENABLED))
				&& Utility.isAuditLogsDatabaseEnabled();
	}

	/**
	 * Whether the calls to apps are counted on this server.
	 *
	 * @return true when both the audit logs database and app usage are on
	 */
	public static boolean isUsageEnabled() {
		return Boolean.parseBoolean(Utility.getDIHelperProperty(Constants.APP_USAGE_ENABLED))
				&& Utility.isAuditLogsDatabaseEnabled();
	}

	/**
	 * The lowest level that is kept.
	 *
	 * @return APP_LOGS_LEVEL, or INFO when it is not set
	 */
	public static Level lowestLevel() {
		return Level.toLevel(ValueUtils.trimToNull(Utility.getDIHelperProperty(Constants.APP_LOGS_LEVEL)), Level.INFO);
	}

	/**
	 * Reads a page of an app's lines from every server, newest first.
	 *
	 * @param filter which lines
	 * @param limit  the most lines to return
	 * @param offset how many of the newest lines to skip
	 * @return the lines
	 * @throws Exception when the table cannot be read
	 */
	public static List<AppLogLine> getAppLogs(AppLogFilter filter, int limit, int offset) throws Exception {
		List<Object> values = new ArrayList<>();
		StringBuilder sql = new StringBuilder("SELECT LOG_ID, LOG_TIMESTAMP, LOG_LEVEL, SOURCE, LOGGER_NAME, MESSAGE, ")
				.append("DETAILS, POD, REQUEST_ID, INSIGHT_ID, USER_ID, USER_TYPE FROM APP_LOGS WHERE PROJECT_ID = ?");
		values.add(filter.projectId());
		if (filter.start() != null) {
			sql.append(" AND LOG_TIMESTAMP >= ?");
			values.add(AppLogsAppender.utc(filter.start().toEpochMilli()));
		}
		if (filter.end() != null) {
			sql.append(" AND LOG_TIMESTAMP <= ?");
			values.add(AppLogsAppender.utc(filter.end().toEpochMilli()));
		}
		if (filter.levels() != null && !filter.levels().isEmpty()) {
			sql.append(" AND LOG_LEVEL IN (").append(QueryExecutionUtility.placeholders(filter.levels().size()))
					.append(')');
			values.addAll(filter.levels());
		}
		addEquals(sql, values, "SOURCE", filter.source());
		addEquals(sql, values, "POD", filter.pod());
		addEquals(sql, values, "REQUEST_ID", filter.requestId());
		addEquals(sql, values, "USER_ID", filter.userId());
		if (filter.userId() != null) {
			addEquals(sql, values, "USER_TYPE", filter.userType());
		}
		if (filter.searchTerm() != null) {
			sql.append(" AND LOWER(MESSAGE) LIKE ? ESCAPE '!'");
			values.add('%' + filter.searchTerm().toLowerCase().replace("!", "!!").replace("%", "!%").replace("_", "!_")
					+ '%');
		}
		// ids are made in time order, so they settle lines of the same millisecond
		sql.append(" ORDER BY LOG_TIMESTAMP DESC, LOG_ID DESC");

		IRDBMSEngine database = SystemEngineRegistry.getAuditLogsDb();
		sql = database.getQueryUtil().addLimitOffsetToQuery(sql, limit, offset);
		return QueryExecutionUtility.queryList(database, sql.toString(), statement -> bind(statement, values),
				row -> new AppLogLine(row.getString(1), Utility.getSqlTimestampToString(row.getTimestamp(2)),
						row.getString(3), row.getString(4), row.getString(5), row.getString(6), row.getString(7),
						row.getString(8), row.getString(9), row.getString(10), row.getString(11), row.getString(12)));
	}

	private static void addEquals(StringBuilder sql, List<Object> values, String column, String value) {
		if (value != null) {
			sql.append(" AND ").append(column).append(" = ?");
			values.add(value);
		}
	}

	private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
		for (int index = 0; index < values.size(); index++) {
			if (values.get(index) instanceof Timestamp time) {
				statement.setTimestamp(index + 1, time);
			} else {
				statement.setString(index + 1, (String) values.get(index));
			}
		}
	}

	/**
	 * Starts the thread that deletes old rows. Every server runs one: they only ever
	 * delete rows past the same age, so running at once does no harm.
	 */
	static void startCleanup() {
		Thread cleanup = new Thread(() -> {
			try {
				// servers that start together do not all begin at once
				Thread.sleep(Duration.ofMinutes(ThreadLocalRandom.current().nextLong(5, 60)));
				while (true) {
					try {
						deleteOlderThan("APP_LOGS", "LOG_TIMESTAMP",
								daysAgo(Constants.APP_LOGS_RETENTION_DAYS, DEFAULT_RETENTION_DAYS));
						Instant usageCutoff = daysAgo(Constants.APP_USAGE_RETENTION_DAYS, DEFAULT_USAGE_RETENTION_DAYS);
						deleteOlderThan("APP_METRICS", "METRIC_MINUTE", usageCutoff);
						AppUsageDbUtils.rollUpHours(Instant.now().minus(Duration.ofDays(KEEP_MINUTES_DAYS)));
						deleteOlderThan("APP_USERS", "USAGE_DAY", usageCutoff);
						// the server's own tables are kept whole unless a setting says how long
						if (isSet(Constants.SERVER_LOGS_RETENTION_DAYS)) {
							deleteOlderThan("SERVER_LOGS", "LOG_TIMESTAMP",
									daysAgo(Constants.SERVER_LOGS_RETENTION_DAYS, KEEP_ALL_DAYS));
						}
						if (isSet(Constants.AUDIT_LOGS_RETENTION_DAYS)) {
							deleteOlderThan("AUDIT_LOGS", "LOG_TIMESTAMP",
									daysAgo(Constants.AUDIT_LOGS_RETENTION_DAYS, KEEP_ALL_DAYS));
						}
					} catch (InterruptedException e) {
						throw e;
					} catch (Exception e) {
						classLogger.error("Could not delete old log rows", e);
					}
					Thread.sleep(CLEANUP_INTERVAL);
				}
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
		}, "AppLogs-Cleanup");
		cleanup.setDaemon(true);
		cleanup.start();
	}

	/**
	 * Deletes a table's rows from before a time, an hour of them in each transaction.
	 *
	 * @param table  the table
	 * @param column the column with the time of a row
	 * @param cutoff the time
	 * @return how many rows were deleted
	 * @throws Exception when a delete fails
	 */
	static long deleteOlderThan(String table, String column, Instant cutoff) throws Exception {
		IRDBMSEngine database = SystemEngineRegistry.getAuditLogsDb();
		Timestamp end = AppLogsAppender.utc(cutoff.toEpochMilli());
		long deleted = 0;
		while (true) {
			Timestamp oldest = QueryExecutionUtility.queryOne(database,
					"SELECT MIN(" + column + ") FROM " + table + " WHERE " + column + " < ?",
					statement -> statement.setTimestamp(1, end), row -> row.getTimestamp(1));
			if (oldest == null) {
				return deleted;
			}
			Timestamp stepEnd = Timestamp.valueOf(oldest.toLocalDateTime().plus(DELETE_STEP));
			Timestamp before = stepEnd.before(end) ? stepEnd : end;
			deleted += QueryExecutionUtility.executeUpdate(database,
					"DELETE FROM " + table + " WHERE " + column + " < ?",
					statement -> statement.setTimestamp(1, before));
		}
	}

	private static boolean isSet(String setting) {
		return ValueUtils.trimToNull(Utility.getDIHelperProperty(setting)) != null;
	}

	/** The time as many days ago as a setting says, or a default when it is not set */
	private static Instant daysAgo(String setting, int defaultDays) {
		int days = defaultDays;
		String value = ValueUtils.trimToNull(Utility.getDIHelperProperty(setting));
		if (value != null) {
			try {
				days = Math.max(1, Integer.parseInt(value));
			} catch (NumberFormatException e) {
				classLogger.warn("{} is not a whole number: {}", setting, value);
			}
		}
		return Instant.now().minus(Duration.ofDays(days));
	}
}
