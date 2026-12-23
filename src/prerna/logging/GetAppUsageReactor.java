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

import prerna.auth.utils.SecurityProjectUtils;
import prerna.engine.logging.AppLogsDbUtils;
import prerna.engine.logging.AppUsageDbUtils;
import prerna.engine.logging.AppUsageDbUtils.AppUsageReport;
import prerna.reactor.AbstractReactor;
import prerna.reactor.ReactorDefinition;
import prerna.sablecc2.om.PixelDataType;
import prerna.sablecc2.om.PixelOperationType;
import prerna.sablecc2.om.ReactorKeysEnum;
import prerna.sablecc2.om.nounmeta.NounMetadata;
import prerna.util.ValueUtils;

/**
 * Returns how much an app was used: its calls, errors, times and people, added up
 * over every server. It holds only counts, so the app's owners and editors both
 * read it.
 */
public class GetAppUsageReactor extends AbstractReactor {

	private static final Duration DEFAULT_RANGE = Duration.ofDays(1);
	/** About how many points the calls over time have */
	private static final int POINTS = 96;

	public GetAppUsageReactor() {
		this.keysToGet = new String[] { ReactorKeysEnum.PROJECT.getKey(), ReactorKeysEnum.START_DATE.getKey(),
				ReactorKeysEnum.END_DATE.getKey() };
		this.keyRequired = new int[] { 1, 0, 0 };
	}

	@Override
	public NounMetadata execute() {
		if (!AppLogsDbUtils.isUsageEnabled()) {
			throw new IllegalArgumentException("App usage has not been enabled on this instance");
		}
		organizeKeys();
		String projectId = ValueUtils.trimToNull(this.keyValue.get(ReactorKeysEnum.PROJECT.getKey()));
		if (projectId == null || !SecurityProjectUtils.userCanEditProject(this.insight.getUser(), projectId)) {
			throw new IllegalArgumentException(
					"Project id '" + projectId + "' does not exist or user does not have access to its usage");
		}
		Instant end = instant(ReactorKeysEnum.END_DATE, Instant.now());
		Instant start = instant(ReactorKeysEnum.START_DATE, end.minus(DEFAULT_RANGE));
		if (!start.isBefore(end)) {
			throw new IllegalArgumentException("Start date must be before End date");
		}
		int stepMinutes = (int) Math.max(1, Duration.between(start, end).toMinutes() / POINTS);
		try {
			return new NounMetadata(AppUsageDbUtils.getUsage(projectId, start, end, stepMinutes),
					PixelDataType.CUSTOM_DATA_STRUCTURE, PixelOperationType.LOGGING_DATA);
		} catch (Exception e) {
			throw new IllegalArgumentException("Could not read the usage of this app", e);
		}
	}

	private Instant instant(ReactorKeysEnum key, Instant defaultValue) {
		String text = ValueUtils.trimToNull(this.keyValue.get(key.getKey()));
		return text == null ? defaultValue : Instant.parse(text);
	}

	@Override
	public ReactorDefinition getReactorDefinition() {
		return super.getReactorDefinition()
				.description("Returns how much an app was used, added up over every server: its calls, errors, times and "
						+ "how many people used it. The app's owners and editors can read it.")
				.key(ReactorKeysEnum.PROJECT, "The app's project id")
				.key(ReactorKeysEnum.START_DATE,
						"The earliest time, such as 2026-01-31T14:00:00Z. Defaults to a day before the latest time")
				.key(ReactorKeysEnum.END_DATE, "The latest time, such as 2026-01-31T15:00:00Z. Defaults to now")
				.output(AppUsageReport.class, "The total, the number of people, the calls over time and by server");
	}
}
