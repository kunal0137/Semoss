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

import java.util.List;

import org.apache.logging.log4j.Level;

import prerna.engine.logging.AppLogsDbUtils.AppLogFilter;
import prerna.engine.logging.AppLogsDbUtils.AppLogLine;
import prerna.util.Constants;
import prerna.util.Utility;
import prerna.util.ValueUtils;

/**
 * Where the log lines of apps are kept. {@code AppLogsAppender} writes every line
 * by its store's rules, and {@code GetAppLogs} reads through it, so the check of
 * who may read a line is the same for every store.
 */
public interface AppLogStore {

	/**
	 * Whether a line is written to the APP_LOGS table.
	 *
	 * @param level the line's level
	 * @return true when the table keeps it
	 */
	boolean isKeptInDatabase(Level level);

	/**
	 * Whether every line is printed to standard output as one line of JSON, for the
	 * cluster's log collector to pick up.
	 *
	 * @return true when lines are printed
	 */
	boolean isPrinted();

	/**
	 * The lowest level {@link #read} can return.
	 *
	 * @return the level
	 */
	Level lowestReadableLevel();

	/**
	 * Reads a page of an app's lines from every server, newest first.
	 *
	 * @param filter which lines
	 * @param limit  the most lines to return
	 * @param offset how many of the newest lines to skip
	 * @return the lines
	 * @throws Exception when the store cannot be read
	 */
	List<AppLogLine> read(AppLogFilter filter, int limit, int offset) throws Exception;

	/**
	 * The store this instance uses.
	 *
	 * @return the store APP_LOGS_STORE names, or {@link #DATABASE}
	 */
	static AppLogStore current() {
		String name = ValueUtils.trimToNull(Utility.getDIHelperProperty(Constants.APP_LOGS_STORE));
		return "LOG_SYSTEM".equalsIgnoreCase(name) ? LOG_SYSTEM : DATABASE;
	}

	/** Keeps every line in the APP_LOGS table: for a small install */
	AppLogStore DATABASE = new DatabaseAppLogStore(Level.INFO, false);

	/**
	 * Keeps warnings and errors in the table, and prints every line for the
	 * cluster's own log system: for an install with many users. Until a reader for
	 * that log system is added here, the INFO lines are read there.
	 */
	AppLogStore LOG_SYSTEM = new DatabaseAppLogStore(Level.WARN, true);

	/**
	 * A store that reads from the APP_LOGS table.
	 *
	 * @param lowestReadableLevel the lowest level the table keeps
	 * @param isPrinted           whether every line is also printed
	 */
	record DatabaseAppLogStore(Level lowestReadableLevel, boolean isPrinted) implements AppLogStore {

		@Override
		public boolean isKeptInDatabase(Level level) {
			return level.isMoreSpecificThan(this.lowestReadableLevel);
		}

		@Override
		public List<AppLogLine> read(AppLogFilter filter, int limit, int offset) throws Exception {
			return AppLogsDbUtils.getAppLogs(filter, limit, offset);
		}
	}
}
