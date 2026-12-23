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

import java.util.HashMap;
import java.util.Map;

import org.apache.logging.log4j.ThreadContext;

import prerna.engine.logging.AppLogsDbUtils;

/**
 * Marks the lines logged while a pixel runs with the app it runs for, so
 * {@link AppLogsAppender} knows which app a line belongs to. The app is kept
 * in the logging context, which a pixel job and a call to Python take along.
 *
 * <p>
 * Closing puts back what the thread had before, so nothing stays on a thread the
 * server uses again.
 * </p>
 */
public final class AppLogContext implements AutoCloseable {

	private static final ThreadLocal<AppLogContext> CURRENT = new ThreadLocal<>();

	private final AppLogContext outer;
	private final String outerAppId;
	private final String outerInsightId;

	private AppLogContext() {
		this.outer = CURRENT.get();
		this.outerAppId = ThreadContext.get(SemossLogUtils.APP_ID);
		this.outerInsightId = ThreadContext.get(SemossLogUtils.INSIGHT_ID);
	}

	/**
	 * Marks this thread's lines with an app until the result is closed.
	 *
	 * @param appId     the app's project id, or null when the pixel runs for no app
	 * @param insightId the insight the pixel runs in
	 * @return the open context
	 */
	public static AppLogContext open(String appId, String insightId) {
		AppLogContext context = new AppLogContext();
		CURRENT.set(context);
		set(SemossLogUtils.APP_ID, appId);
		set(SemossLogUtils.INSIGHT_ID, insightId);
		return context;
	}

	/**
	 * Marks the rest of the open context's lines with another app, for a pixel that
	 * switches app partway through. Does nothing when no context is open.
	 *
	 * @param appId the app's project id, or null for no app
	 */
	public static void switchApp(String appId) {
		if (CURRENT.get() != null) {
			set(SemossLogUtils.APP_ID, appId);
		}
	}

	/**
	 * A copy of a logging context that names no app. A Python process serves every
	 * app of its user, so the thread that reads from it must not keep the app of the
	 * request that started it.
	 *
	 * @param context the logging context, or null
	 * @return the copy
	 */
	public static Map<String, String> withoutApp(Map<String, String> context) {
		Map<String, String> copy = context == null ? new HashMap<>() : new HashMap<>(context);
		copy.remove(SemossLogUtils.APP_ID);
		copy.remove(SemossLogUtils.INSIGHT_ID);
		return copy;
	}

	/**
	 * Whether this is a call to the app from outside, and not a pixel the app runs
	 * within a call, such as one its Python runs.
	 *
	 * @return true when no app was marked on the thread before
	 */
	public boolean isOutermost() {
		return this.outer == null && this.outerAppId == null;
	}

	/**
	 * Counts a call to the app that is open on this thread, for the person whose
	 * request it is.
	 *
	 * @param durationMs how long the call took
	 * @param failed     whether it ended in an error
	 */
	public void countCall(long durationMs, boolean failed) {
		String appId = ThreadContext.get(SemossLogUtils.APP_ID);
		if (isOutermost() && appId != null && AppLogsDbUtils.isUsageEnabled()) {
			AppUsage.record(appId, ThreadContext.get(SemossLogUtils.USER_ID),
					ThreadContext.get(SemossLogUtils.USER_TYPE), durationMs, failed);
		}
	}

	@Override
	public void close() {
		set(SemossLogUtils.APP_ID, this.outerAppId);
		set(SemossLogUtils.INSIGHT_ID, this.outerInsightId);
		if (this.outer == null) {
			CURRENT.remove();
		} else {
			CURRENT.set(this.outer);
		}
	}

	private static void set(String key, String value) {
		if (value == null || value.isBlank()) {
			ThreadContext.remove(key);
		} else {
			ThreadContext.put(key, value);
		}
	}
}
