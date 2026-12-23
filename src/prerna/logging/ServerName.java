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

import java.net.InetAddress;
import java.net.UnknownHostException;

import prerna.util.ValueUtils;

/**
 * The name of this server, which tells the rows of several servers apart when
 * they write to one table. On Kubernetes it is the pod's name.
 */
public final class ServerName {

	private static final String NAME = resolve();

	private ServerName() {

	}

	/**
	 * This server's name.
	 *
	 * @return the POD_NAME or HOSTNAME environment variable, or else the machine's
	 *         own name
	 */
	public static String get() {
		return NAME;
	}

	private static String resolve() {
		// Kubernetes sets HOSTNAME to the pod's name, so POD_NAME is only needed where
		// the pod uses the machine's network
		for (String variable : new String[] { "POD_NAME", "HOSTNAME" }) {
			String name = ValueUtils.trimToNull(System.getenv(variable));
			if (name != null) {
				return name;
			}
		}
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException e) {
			return "unknown";
		}
	}
}
