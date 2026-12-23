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

import java.io.PrintWriter;
import java.io.Serializable;
import java.io.StringWriter;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.Filter;
import org.apache.logging.log4j.core.Layout;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.config.plugins.Plugin;
import org.apache.logging.log4j.core.config.plugins.PluginAttribute;
import org.apache.logging.log4j.core.config.plugins.PluginElement;
import org.apache.logging.log4j.core.config.plugins.PluginFactory;
import org.apache.logging.log4j.core.impl.Log4jLogEvent;
import org.apache.logging.log4j.message.SimpleMessage;
import org.apache.logging.log4j.util.ReadOnlyStringMap;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import prerna.engine.api.IRDBMSEngine;
import prerna.engine.logging.AppLogStore;
import prerna.engine.logging.AppLogsDbUtils;
import prerna.engine.logging.AuditLogsDbUtils;
import prerna.reactor.LogMessage;
import prerna.util.Constants;
import prerna.util.SystemEngineRegistry;
import prerna.util.Utility;

/**
 * Stores the log lines of apps in the {@code APP_LOGS} table of the AuditLogs
 * database. Every server writes to the same table and names itself in the
 * {@code POD} column, so one query reads an app's lines from all of them.
 *
 * <p>
 * A line is kept when it was logged while a pixel ran for an app
 * ({@link AppLogContext}), and it is one of these:
 * </p>
 * <ul>
 * <li>{@code PYTHON}: what the app's Python prints, INFO and up</li>
 * <li>{@code JAVA}: what the app's own Java classes log, INFO and up</li>
 * <li>{@code PIXEL}: a LogMessage pixel</li>
 * <li>{@code PLATFORM}: what SEMOSS or a library logs meanwhile, ERROR and
 * up, since its warnings can repeat on every query</li>
 * </ul>
 *
 * <p>
 * Each app can store a set number of lines a minute on each server, so one app
 * in a loop cannot fill the table or push out the lines of others.
 * </p>
 *
 * <p>
 * An install with many users keeps only warnings and errors in the table, and
 * sends every line to its own log system. {@link AppLogStore} says which of the
 * two applies.
 * </p>
 */
@Plugin(name = "AppLogsAppender", category = "Core", elementType = "appender", printObject = true)
public class AppLogsAppender extends AbstractBatchingJdbcAppender {

	public static final String PYTHON = "PYTHON";
	public static final String JAVA = "JAVA";
	public static final String PIXEL = "PIXEL";
	public static final String PLATFORM = "PLATFORM";

	private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

	/** The longest MESSAGE; the whole text of a longer one goes to DETAILS */
	public static final int MESSAGE_LENGTH = 2_000;
	private static final int DETAILS_LENGTH = 32_000;
	private static final int TEXT_LENGTH = 255;

	private static final int DEFAULT_MAX_QUEUED_ROWS = 20_000;
	private static final int DEFAULT_MAX_QUEUED_MB = 32;
	private static final int DEFAULT_MAX_LINES_PER_MINUTE = 6_000;
	private static final long MINUTE_MS = 60_000;

	private static final String LOG_MESSAGE_LOGGER = LogMessage.class.getName();

	private static final List<Column> COLUMNS = List.of(Column.text("LOG_ID", TEXT_LENGTH),
			Column.text("PROJECT_ID", TEXT_LENGTH), Column.text("POD", TEXT_LENGTH),
			Column.of("LOG_TIMESTAMP", ColumnType.TIMESTAMP), Column.text("LOG_LEVEL", 50), Column.text("SOURCE", 50),
			Column.text("LOGGER_NAME", TEXT_LENGTH), Column.text("MESSAGE", MESSAGE_LENGTH),
			Column.of("DETAILS", ColumnType.CLOB), Column.text("REQUEST_ID", TEXT_LENGTH),
			Column.text("INSIGHT_ID", TEXT_LENGTH), Column.text("USER_ID", TEXT_LENGTH),
			Column.text("USER_TYPE", TEXT_LENGTH));

	/** How many lines an app logged in the minute it last logged in */
	private record MinuteCount(long minute, int lines) {
	}

	private final int maxLinesPerMinute;
	private final Map<String, MinuteCount> linesByApp = new ConcurrentHashMap<>();

	protected AppLogsAppender(String name, Filter filter, Layout<? extends Serializable> layout,
			boolean ignoreExceptions, int batchSize, long flushIntervalMs, int maxQueuedRows, int maxQueuedMb,
			int maxLinesPerMinute) {
		super(name, filter, layout, ignoreExceptions, "APP_LOGS", COLUMNS, batchSize, flushIntervalMs, maxQueuedRows,
				maxQueuedMb);
		this.maxLinesPerMinute = maxLinesPerMinute;
	}

	@Override
	public void append(LogEvent event) {
		if (!isAppLine(event) || !AppLogsDbUtils.isEnabled()
				|| !event.getLevel().isMoreSpecificThan(AppLogsDbUtils.lowestLevel())) {
			return;
		}
		long minute = event.getTimeMillis() / MINUTE_MS;
		int lines = this.linesByApp.merge(appId(event), new MinuteCount(minute, 1),
				(last, first) -> last.minute() == minute ? new MinuteCount(minute, last.lines() + 1) : first).lines();
		if (lines <= this.maxLinesPerMinute) {
			store(event);
		} else if (lines == this.maxLinesPerMinute + 1) {
			store(limitNote(event));
		}
	}

	private void store(LogEvent event) {
		AppLogStore store = AppLogStore.current();
		if (store.isKeptInDatabase(event.getLevel())) {
			super.append(event);
		}
		if (store.isPrinted()) {
			System.out.println(json(event));
		}
	}

	/** The row of a line as one line of JSON, with the table's column names */
	String json(LogEvent event) {
		Object[] row = columnValues(event);
		Map<String, Object> line = new LinkedHashMap<>();
		line.put("log", "APP_LOGS");
		for (int index = 0; index < row.length; index++) {
			if (row[index] != null) {
				Object value = row[index] instanceof Timestamp time ? Utility.getSqlTimestampToString(time)
						: row[index];
				line.put(COLUMNS.get(index + 1).name(), value);
			}
		}
		return GSON.toJson(line);
	}

	/** The line stored in place of the first one past the limit */
	private LogEvent limitNote(LogEvent event) {
		return new Log4jLogEvent.Builder(event).setLoggerName(AppLogsAppender.class.getName()).setLevel(Level.WARN)
				.setMessage(new SimpleMessage("This app logged more than " + this.maxLinesPerMinute
						+ " lines in a minute on this server. The rest of that minute's lines are not kept."))
				.setThrown(null).build();
	}

	/**
	 * Whether a log event is a line the app itself wrote, which goes to APP_LOGS and
	 * not to SERVER_LOGS as well. An error of the platform goes to both,
	 * so neither the app's owner nor the server's operator misses it.
	 *
	 * @param event the log event
	 * @return true when APP_LOGS alone keeps the line
	 */
	static boolean isAppsOwnLine(LogEvent event) {
		return isAppLine(event) && !PLATFORM.equals(sourceOf(event.getLoggerName())) && AppLogsDbUtils.isEnabled();
	}

	/**
	 * Whether a log event is a line of an app: logged while a pixel ran for an app,
	 * by the app itself at INFO or up, or by anything else at ERROR or up.
	 *
	 * @param event the log event
	 * @return true when the line is kept for the app
	 */
	static boolean isAppLine(LogEvent event) {
		String appId = appId(event);
		if (appId == null || appId.isBlank()) {
			return false;
		}
		Level lowest = PLATFORM.equals(sourceOf(event.getLoggerName())) ? Level.ERROR : Level.INFO;
		return event.getLevel().isMoreSpecificThan(lowest);
	}

	static String sourceOf(String loggerName) {
		if (Constants.PY_LOGGER_NAME.equals(loggerName)) {
			return PYTHON;
		}
		if (LOG_MESSAGE_LOGGER.equals(loggerName)) {
			return PIXEL;
		}
		return AppLoggers.isApp(loggerName) ? JAVA : PLATFORM;
	}

	private static String appId(LogEvent event) {
		return event.getContextData().getValue(SemossLogUtils.APP_ID);
	}

	@Override
	protected IRDBMSEngine targetDatabase() {
		return AuditLogsDbUtils.isInitalized() ? SystemEngineRegistry.getAuditLogsDb() : null;
	}

	@Override
	protected Object[] columnValues(LogEvent event) {
		String message = MaskingPatternConverter.mask(textOf(event));
		ReadOnlyStringMap context = event.getContextData();
		Object[] values = unstorableEventValues(event, message);
		put(values, "DETAILS", details(message, event.getThrown()));
		put(values, "REQUEST_ID", context.getValue(SemossLogUtils.REQUEST_ID));
		put(values, "INSIGHT_ID", context.getValue(SemossLogUtils.INSIGHT_ID));
		put(values, "USER_ID", context.getValue(SemossLogUtils.USER_ID));
		put(values, "USER_TYPE", context.getValue(SemossLogUtils.USER_TYPE));
		return values;
	}

	/**
	 * The text of a line. An error SEMOSS logs often repeats the whole pixel with
	 * what the person typed, so for those the error's own text is kept.
	 */
	private static String textOf(LogEvent event) {
		boolean isPlatformError = event.getThrown() != null && PLATFORM.equals(sourceOf(event.getLoggerName()));
		return isPlatformError ? event.getThrown().toString() : event.getMessage().getFormattedMessage();
	}

	@Override
	protected Object[] unstorableEventValues(LogEvent event, String note) {
		Object[] values = newValues();
		put(values, "PROJECT_ID", appId(event));
		put(values, "POD", ServerName.get());
		put(values, "LOG_TIMESTAMP", utc(event.getTimeMillis()));
		put(values, "LOG_LEVEL", event.getLevel().toString());
		put(values, "SOURCE", sourceOf(event.getLoggerName()));
		put(values, "LOGGER_NAME", event.getLoggerName());
		put(values, "MESSAGE", note);
		return values;
	}

	/**
	 * A time as the table holds it: in UTC, whatever the server's own time zone, so
	 * the rows of every server sort together.
	 *
	 * @param epochMs the time, in milliseconds
	 * @return the time in UTC
	 */
	public static Timestamp utc(long epochMs) {
		return Timestamp.valueOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(epochMs), ZoneOffset.UTC));
	}

	/**
	 * What does not fit in MESSAGE: the whole message when it is too long, and the
	 * stack trace. Null when there is nothing more to show.
	 */
	private static String details(String message, Throwable thrown) {
		StringBuilder details = new StringBuilder();
		if (message != null && message.length() > MESSAGE_LENGTH) {
			details.append(message).append('\n');
		}
		if (thrown != null) {
			StringWriter stackTrace = new StringWriter();
			MaskedThrowable.of(thrown).printStackTrace(new PrintWriter(stackTrace));
			details.append(stackTrace);
		}
		if (details.length() > DETAILS_LENGTH) {
			details.setLength(DETAILS_LENGTH);
		}
		return details.isEmpty() ? null : details.toString();
	}

	@PluginFactory
	public static AppLogsAppender createAppender(@PluginAttribute("name") String name,
			@PluginElement("Filter") Filter filter, @PluginElement("Layout") Layout<? extends Serializable> layout,
			@PluginAttribute(value = "ignoreExceptions", defaultBoolean = true) boolean ignoreExceptions,
			@PluginAttribute(value = "batchSize", defaultInt = DEFAULT_BATCH_SIZE) int batchSize,
			@PluginAttribute(value = "flushIntervalMs", defaultLong = DEFAULT_FLUSH_INTERVAL_MS) long flushIntervalMs,
			@PluginAttribute(value = "maxQueuedRows", defaultInt = DEFAULT_MAX_QUEUED_ROWS) int maxQueuedRows,
			@PluginAttribute(value = "maxQueuedMb", defaultInt = DEFAULT_MAX_QUEUED_MB) int maxQueuedMb,
			@PluginAttribute(value = "maxLinesPerMinute", defaultInt = DEFAULT_MAX_LINES_PER_MINUTE) int maxLinesPerMinute) {

		if (name == null) {
			LOGGER.error("No name provided for AppLogsAppender");
			return null;
		}
		return new AppLogsAppender(name, filter, layout, ignoreExceptions, batchSize, flushIntervalMs,
				maxQueuedRows, maxQueuedMb, maxLinesPerMinute);
	}
}
