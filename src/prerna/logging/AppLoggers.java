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

import java.util.Collection;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.Configurator;

/**
 * The loggers of the Java classes apps bring. The root logger keeps WARN and up,
 * so an app's own INFO lines would be lost. Each package that holds an app's
 * reactors is set to INFO instead, which leaves every library at WARN.
 */
public final class AppLoggers {

	private static final Set<String> NAMES = ConcurrentHashMap.newKeySet();
	private static final AtomicBoolean LISTENING = new AtomicBoolean();

	private AppLoggers() {

	}

	/**
	 * Keeps the INFO lines of an app's classes: those in the packages of its
	 * reactors, and in the packages below them. A reactor in no package counts
	 * alone.
	 *
	 * @param reactors the app's reactor classes
	 */
	public static void register(Collection<? extends Class<?>> reactors) {
		for (Class<?> reactor : reactors) {
			String name = reactor.getPackageName().isEmpty() ? reactor.getName() : reactor.getPackageName();
			if (!isPlatform(name) && NAMES.add(name)) {
				Configurator.setLevel(name, Level.INFO);
			}
		}
		// log4j reads log4j2.xml again when it changes, which drops these levels
		if (!NAMES.isEmpty() && LISTENING.compareAndSet(false, true)
				&& LogManager.getContext(false) instanceof LoggerContext context) {
			context.addPropertyChangeListener(change -> {
				if (LoggerContext.PROPERTY_CONFIG.equals(change.getPropertyName())) {
					NAMES.forEach(name -> Configurator.setLevel(name, Level.INFO));
				}
			});
		}
	}

	/**
	 * Whether a logger belongs to a class an app brought.
	 *
	 * @param loggerName the logger's name
	 * @return true when an app's package holds it
	 */
	public static boolean isApp(String loggerName) {
		if (loggerName == null || isPlatform(loggerName)) {
			return false;
		}
		for (String name = loggerName; !name.isEmpty(); name = parent(name)) {
			if (NAMES.contains(name)) {
				return true;
			}
		}
		return false;
	}

	private static String parent(String name) {
		int dot = name.lastIndexOf('.');
		return dot < 0 ? "" : name.substring(0, dot);
	}

	private static boolean isPlatform(String name) {
		return name.equals("prerna") || name.startsWith("prerna.");
	}
}
