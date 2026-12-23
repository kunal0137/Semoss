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

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.config.plugins.PluginAttribute;
import org.apache.logging.log4j.core.config.plugins.PluginFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.ObjectMessage;

import prerna.engine.api.IRDBMSEngine;
import prerna.engine.logging.AppLogsDbUtils;
import prerna.engine.logging.AuditLogsDbUtils;
import prerna.logging.AppUsage.AppCounts;
import prerna.logging.AppUsage.AppUser;
import prerna.util.SystemEngineRegistry;

/**
 * Stores what {@link AppUsage} counted, once a minute and when the server stops.
 * It is an appender only for the way {@link AbstractBatchingJdbcAppender} delivers
 * rows: in the background, with retries, and written out on shutdown. No logger
 * uses it. One appender writes one table, so {@code log4j2.xml} has two:
 * {@code APP_METRICS} holds a row for each app, server and minute it was called
 * in, and {@code APP_USERS} a row for each person, app, day and server.
 */
@Plugin(name = "AppUsageAppender", category = "Core", elementType = "appender", printObject = true)
public class AppUsageAppender extends AbstractBatchingJdbcAppender {

	private static final String METRICS_TABLE = "APP_METRICS";
	private static final String USERS_TABLE = "APP_USERS";
	private static final int TEXT_LENGTH = 255;
	private static final int BATCH_SIZE = 500;
	private static final int MAX_QUEUED_ROWS = 20_000;
	private static final int MAX_QUEUED_MB = 32;

	private final String table;
	private final Thread timer;

	protected AppUsageAppender(String name, String table) {
		super(name, null, null, true, table, columns(table), BATCH_SIZE, DEFAULT_FLUSH_INTERVAL_MS, MAX_QUEUED_ROWS,
				MAX_QUEUED_MB);
		this.table = table;
		this.timer = new Thread(this::storeEveryMinute, name + "-Timer");
		this.timer.setDaemon(true);
	}

	private static List<Column> columns(String table) {
		List<Column> columns = new ArrayList<>(
				List.of(Column.text("LOG_ID", TEXT_LENGTH), Column.text("PROJECT_ID", TEXT_LENGTH)));
		if (METRICS_TABLE.equals(table)) {
			columns.add(Column.text("POD", TEXT_LENGTH));
			columns.add(Column.of("METRIC_MINUTE", ColumnType.TIMESTAMP));
			columns.add(Column.of("CALLS", ColumnType.INTEGER));
			columns.add(Column.of("ERRORS", ColumnType.INTEGER));
			columns.add(Column.of("DURATION_MS", ColumnType.INTEGER));
			for (int range = 0; range <= AppUsage.RANGES_MS.length; range++) {
				columns.add(Column.of(rangeColumn(range), ColumnType.INTEGER));
			}
		} else if (USERS_TABLE.equals(table)) {
			columns.add(Column.of("USAGE_DAY", ColumnType.TIMESTAMP));
			columns.add(Column.text("USER_ID", TEXT_LENGTH));
			columns.add(Column.text("USER_TYPE", TEXT_LENGTH));
		} else {
			throw new IllegalArgumentException("Table must be " + METRICS_TABLE + " or " + USERS_TABLE);
		}
		return columns;
	}

	/**
	 * The column that counts the calls of one range of times.
	 *
	 * @param range the range's index in {@link AppUsage#RANGES_MS}, or its length for
	 *              the calls that took longer
	 * @return the column, such as UP_TO_100_MS
	 */
	public static String rangeColumn(int range) {
		return range < AppUsage.RANGES_MS.length ? "UP_TO_" + AppUsage.RANGES_MS[range] + "_MS" : "LONGER";
	}

	@Override
	public void start() {
		super.start();
		if (this.timer.getState() == Thread.State.NEW) {
			this.timer.start();
		}
	}

	@Override
	public boolean stop(long timeout, TimeUnit timeUnit) {
		this.timer.interrupt();
		// what was counted since the last full minute goes out with the queue
		store(System.currentTimeMillis());
		return super.stop(timeout, timeUnit);
	}

	private void storeEveryMinute() {
		long minuteMs = TimeUnit.MINUTES.toMillis(1);
		try {
			while (true) {
				Thread.sleep(minuteMs - System.currentTimeMillis() % minuteMs);
				// a moment before now, so the counts are kept under the minute that ended
				store(System.currentTimeMillis() - minuteMs / 2);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** Queues a row for everything counted since the last time */
	private void store(long countedAt) {
		if (!AppLogsDbUtils.isUsageEnabled()) {
			return;
		}
		List<?> counted = METRICS_TABLE.equals(this.table) ? AppUsage.takeCounts() : AppUsage.takeNewUsers();
		for (Object row : counted) {
			append(Log4jLogEvent.newBuilder().setLoggerName(getName()).setLevel(Level.INFO)
					.setMessage(new ObjectMessage(row)).setTimeMillis(countedAt).build());
		}
	}

	@Override
	protected IRDBMSEngine targetDatabase() {
		return AuditLogsDbUtils.isInitalized() ? SystemEngineRegistry.getAuditLogsDb() : null;
	}

	@Override
	protected Object[] columnValues(LogEvent event) {
		Object[] values = newValues();
		Object counted = ((ObjectMessage) event.getMessage()).getParameter();
		if (counted instanceof AppCounts counts) {
			put(values, "PROJECT_ID", counts.projectId());
			put(values, "POD", ServerName.get());
			put(values, "METRIC_MINUTE", startOf(event.getTimeMillis(), TimeUnit.MINUTES));
			put(values, "CALLS", (int) counts.calls());
			put(values, "ERRORS", (int) counts.errors());
			put(values, "DURATION_MS", (int) Math.min(Integer.MAX_VALUE, counts.durationMs()));
			for (int range = 0; range < counts.byRange().length; range++) {
				put(values, rangeColumn(range), (int) counts.byRange()[range]);
			}
		} else if (counted instanceof AppUser user) {
			put(values, "PROJECT_ID", user.projectId());
			put(values, "USAGE_DAY", startOf(TimeUnit.DAYS.toMillis(user.day()), TimeUnit.DAYS));
			put(values, "USER_ID", user.userId());
			put(values, "USER_TYPE", user.userType());
		}
		return values;
	}

	private static Timestamp startOf(long epochMs, TimeUnit unit) {
		return AppLogsAppender.utc(epochMs - epochMs % unit.toMillis(1));
	}

	@Override
	protected Object[] unstorableEventValues(LogEvent event, String note) {
		return newValues();
	}

	@PluginFactory
	public static AppUsageAppender createAppender(@PluginAttribute("name") String name,
			@PluginAttribute("table") String table) {
		if (name == null) {
			LOGGER.error("No name provided for AppUsageAppender");
			return null;
		}
		return new AppUsageAppender(name, table);
	}
}
