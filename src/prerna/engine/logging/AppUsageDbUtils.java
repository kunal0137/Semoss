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

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import prerna.engine.api.IRDBMSEngine;
import prerna.logging.AppLogsAppender;
import prerna.logging.AppUsage;
import prerna.logging.AppUsageAppender;
import prerna.util.QueryExecutionUtility;
import prerna.util.SystemEngineRegistry;
import prerna.util.Utility;

/**
 * Reads what every server counted about an app, added up.
 */
public class AppUsageDbUtils {

	/** The calls, errors, total time and ranges of times of the rows a query groups */
	private static final String SUMS = "SUM(CALLS), SUM(ERRORS), SUM(DURATION_MS), "
			+ IntStream.rangeClosed(0, AppUsage.RANGES_MS.length)
					.mapToObj(range -> "SUM(" + AppUsageAppender.rangeColumn(range) + ")")
					.collect(Collectors.joining(", "));

	private AppUsageDbUtils() {

	}

	/**
	 * The calls of one group of rows: a stretch of time, or a server.
	 *
	 * @param group     the start of the time as ISO text in UTC, the server's name,
	 *                  or null for the whole range
	 * @param calls     how many calls there were
	 * @param errors    how many of them failed
	 * @param averageMs the average time of a call
	 * @param p95Ms     the time that 95 in 100 calls took at most, as the upper end
	 *                  of its range of times, or null when it is over the last range
	 */
	public record Usage(String group, long calls, long errors, long averageMs, Integer p95Ms) {
	}

	/**
	 * What an app did in a range of time, on every server.
	 *
	 * @param total   the whole range
	 * @param users   how many different people used it on the days of the range
	 * @param overTime the calls of each stretch of time that had any, oldest first
	 * @param byPod   the calls of each server, for the last days that are kept by the
	 *                minute
	 */
	public record AppUsageReport(Usage total, long users, List<Usage> overTime, List<Usage> byPod) {
	}

	/** Sums that can still be added up */
	private static final class Sums {
		private long calls;
		private long errors;
		private long durationMs;
		private final long[] byRange = new long[AppUsage.RANGES_MS.length + 1];

		void add(ResultSet row) throws Exception {
			this.calls += row.getLong(2);
			this.errors += row.getLong(3);
			this.durationMs += row.getLong(4);
			for (int range = 0; range < this.byRange.length; range++) {
				this.byRange[range] += row.getLong(5 + range);
			}
		}

		Usage usage(String group) {
			return new Usage(group, this.calls, this.errors, this.calls == 0 ? 0 : this.durationMs / this.calls,
					p95());
		}

		private Integer p95() {
			long needed = (long) Math.ceil(this.calls * 0.95);
			long counted = 0;
			for (int range = 0; range < AppUsage.RANGES_MS.length; range++) {
				counted += this.byRange[range];
				if (counted >= needed) {
					return AppUsage.RANGES_MS[range];
				}
			}
			return null;
		}
	}

	/**
	 * Reads what an app did, added up over every server.
	 *
	 * @param projectId   the app
	 * @param start       the earliest time
	 * @param end         the latest time
	 * @param stepMinutes how many minutes one point over time covers
	 * @return the report
	 * @throws Exception when the tables cannot be read
	 */
	public static AppUsageReport getUsage(String projectId, Instant start, Instant end, int stepMinutes)
			throws Exception {
		IRDBMSEngine database = SystemEngineRegistry.getAuditLogsDb();
		Timestamp from = AppLogsAppender.utc(start.toEpochMilli());
		Timestamp to = AppLogsAppender.utc(end.toEpochMilli());
		String matching = " FROM APP_METRICS WHERE PROJECT_ID = ? AND METRIC_MINUTE >= ? AND METRIC_MINUTE <= ? ";
		QueryExecutionUtility.StatementBinder binder = statement -> {
			statement.setString(1, projectId);
			statement.setTimestamp(2, from);
			statement.setTimestamp(3, to);
		};

		Sums total = new Sums();
		List<Usage> overTime = new ArrayList<>();
		long stepMs = stepMinutes * 60_000L;
		Sums[] step = { null };
		long[] stepStart = { 0 };
		QueryExecutionUtility.queryList(database, "SELECT METRIC_MINUTE, " + SUMS + matching
				+ "GROUP BY METRIC_MINUTE ORDER BY METRIC_MINUTE", binder, row -> {
					total.add(row);
					long minute = Instant.parse(Utility.getSqlTimestampToString(row.getTimestamp(1))).toEpochMilli();
					if (step[0] == null || minute >= stepStart[0] + stepMs) {
						if (step[0] != null) {
							overTime.add(step[0].usage(Instant.ofEpochMilli(stepStart[0]).toString()));
						}
						step[0] = new Sums();
						stepStart[0] = minute - minute % stepMs;
					}
					step[0].add(row);
					return null;
				});
		if (step[0] != null) {
			overTime.add(step[0].usage(Instant.ofEpochMilli(stepStart[0]).toString()));
		}

		List<Usage> byPod = QueryExecutionUtility.queryList(database,
				"SELECT POD, " + SUMS + matching + "AND POD IS NOT NULL GROUP BY POD ORDER BY POD", binder, row -> {
					Sums sums = new Sums();
					sums.add(row);
					return sums.usage(row.getString(1));
				});

		// the same person can be served by several servers, so people are counted by
		// login and not added up
		Timestamp firstDay = AppLogsAppender.utc(start.truncatedTo(ChronoUnit.DAYS).toEpochMilli());
		Long users = QueryExecutionUtility.queryOne(database,
				"SELECT COUNT(*) FROM (SELECT DISTINCT USER_ID, USER_TYPE FROM APP_USERS "
						+ "WHERE PROJECT_ID = ? AND USAGE_DAY >= ? AND USAGE_DAY <= ?) PEOPLE",
				statement -> {
					statement.setString(1, projectId);
					statement.setTimestamp(2, firstDay);
					statement.setTimestamp(3, to);
				}, row -> row.getLong(1));
		return new AppUsageReport(total.usage(null), users, overTime, byPod);
	}

	/**
	 * Adds up the rows of each app for every hour that ended before a time, over
	 * every server, and leaves one row for the hour in their place. That row names no
	 * server, which is how an hour that was added up is told apart.
	 *
	 * @param cutoff the time
	 * @return how many hours were added up
	 * @throws Exception when an hour cannot be added up
	 */
	static int rollUpHours(Instant cutoff) throws Exception {
		IRDBMSEngine database = SystemEngineRegistry.getAuditLogsDb();
		Timestamp end = AppLogsAppender.utc(cutoff.truncatedTo(ChronoUnit.HOURS).toEpochMilli());
		int hours = 0;
		while (true) {
			Timestamp oldest = QueryExecutionUtility.queryOne(database,
					"SELECT MIN(METRIC_MINUTE) FROM APP_METRICS WHERE METRIC_MINUTE < ? AND POD IS NOT NULL",
					statement -> statement.setTimestamp(1, end), row -> row.getTimestamp(1));
			if (oldest == null) {
				return hours;
			}
			rollUpHour(database, Timestamp.valueOf(oldest.toLocalDateTime().truncatedTo(ChronoUnit.HOURS)));
			hours++;
		}
	}

	private static void rollUpHour(IRDBMSEngine database, Timestamp hour) throws Exception {
		Timestamp nextHour = Timestamp.valueOf(hour.toLocalDateTime().plusHours(1));
		QueryExecutionUtility.write(database, connection -> {
			Map<String, Sums> byProject = new HashMap<>();
			long[] rows = { 0 };
			QueryExecutionUtility.queryList(connection,
					"SELECT PROJECT_ID, " + SUMS + ", COUNT(*) FROM APP_METRICS "
							+ "WHERE METRIC_MINUTE >= ? AND METRIC_MINUTE < ? GROUP BY PROJECT_ID",
					statement -> {
						statement.setTimestamp(1, hour);
						statement.setTimestamp(2, nextHour);
					}, row -> {
						byProject.computeIfAbsent(row.getString(1), id -> new Sums()).add(row);
						rows[0] += row.getLong(6 + AppUsage.RANGES_MS.length);
						return null;
					});
			int deleted = QueryExecutionUtility.executeUpdate(connection,
					"DELETE FROM APP_METRICS WHERE METRIC_MINUTE >= ? AND METRIC_MINUTE < ?", statement -> {
						statement.setTimestamp(1, hour);
						statement.setTimestamp(2, nextHour);
					});
			if (deleted != rows[0]) {
				// another server added up this hour first, so this one takes nothing back
				throw new IllegalStateException("Usage of the hour " + hour + " changed while it was added up");
			}
			for (Map.Entry<String, Sums> project : byProject.entrySet()) {
				insertHour(connection, project.getKey(), hour, project.getValue());
			}
			return null;
		});
	}

	private static void insertHour(Connection connection, String projectId, Timestamp hour, Sums sums)
			throws Exception {
		String ranges = IntStream.range(0, sums.byRange.length).mapToObj(AppUsageAppender::rangeColumn)
				.collect(Collectors.joining(", "));
		QueryExecutionUtility.executeUpdate(connection,
				"INSERT INTO APP_METRICS (LOG_ID, PROJECT_ID, METRIC_MINUTE, CALLS, ERRORS, DURATION_MS, " + ranges
						+ ") VALUES (" + QueryExecutionUtility.placeholders(6 + sums.byRange.length) + ")",
				statement -> {
					statement.setString(1, UUID.randomUUID().toString());
					statement.setString(2, projectId);
					statement.setTimestamp(3, hour);
					statement.setInt(4, toInt(sums.calls));
					statement.setInt(5, toInt(sums.errors));
					statement.setInt(6, toInt(sums.durationMs));
					for (int range = 0; range < sums.byRange.length; range++) {
						statement.setInt(7 + range, toInt(sums.byRange[range]));
					}
				});
	}

	private static int toInt(long value) {
		return (int) Math.min(Integer.MAX_VALUE, value);
	}
}
