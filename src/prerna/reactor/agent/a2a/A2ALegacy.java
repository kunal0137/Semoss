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
package prerna.reactor.agent.a2a;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Turns what is sent and received into the shapes of A2A 0.3 and back, so the
 * rest of the platform knows only those of 1.0.
 * <p>
 * Agents write 0.3 in two shapes. JSON-RPC names the type of each object in a
 * {@code kind}. HTTP+JSON has no kinds, wraps each result under its type like 1.0,
 * and calls the parts of a message its content. Some agents take and give the
 * first shape over HTTP+JSON too, so a result is read in either.
 * </p>
 */
final class A2ALegacy {

	private static final String KIND = "kind";
	private static final String PARTS = "parts";
	private static final String STATUS = "status";

	private A2ALegacy() {
	}

	/** The parameters of a message in the shape with kinds. */
	static JSONObject withKinds(JSONObject params) {
		JSONObject legacy = withConfiguration(params);
		JSONObject message = legacy.getJSONObject("message").put(KIND, "message").put("role", "user");
		for (Object part : message.getJSONArray(PARTS)) {
			((JSONObject) part).put(KIND, "text");
		}
		return legacy;
	}

	/** The parameters of a message in the shape of HTTP+JSON. */
	static JSONObject withContent(JSONObject params) {
		JSONObject legacy = withConfiguration(params);
		JSONObject message = legacy.getJSONObject("message");
		message.put("content", message.remove(PARTS));
		return legacy;
	}

	/** A copy of the parameters, with what 0.3 calls blocking. */
	private static JSONObject withConfiguration(JSONObject params) {
		JSONObject legacy = new JSONObject(params.toString());
		JSONObject configuration = legacy.optJSONObject("configuration");
		if (configuration != null && configuration.remove("returnImmediately") instanceof Boolean immediately) {
			configuration.put("blocking", !immediately);
		}
		return legacy;
	}

	/** A result, or the event of a stream, in the shape of 1.0. */
	static JSONObject toCurrent(JSONObject result) {
		switch (result.optString(KIND)) {
		case "task":
			return new JSONObject().put("task", task(result));
		case "message":
			return new JSONObject().put("message", message(result));
		case "status-update":
			return new JSONObject().put("statusUpdate", statusUpdate(result));
		case "artifact-update":
			return new JSONObject().put("artifactUpdate", artifactUpdate(result));
		default:
			break;
		}
		if (result.optJSONObject("task") != null) {
			return new JSONObject().put("task", task(result.getJSONObject("task")));
		}
		if (result.optJSONObject("message") != null) {
			return new JSONObject().put("message", message(result.getJSONObject("message")));
		}
		if (result.optJSONObject("statusUpdate") != null) {
			return new JSONObject().put("statusUpdate", statusUpdate(result.getJSONObject("statusUpdate")));
		}
		if (result.optJSONObject("artifactUpdate") != null) {
			return new JSONObject().put("artifactUpdate", artifactUpdate(result.getJSONObject("artifactUpdate")));
		}
		// a task that was asked for comes by itself
		return result.optJSONObject(STATUS) != null ? new JSONObject().put("task", task(result)) : result;
	}

	private static JSONObject task(JSONObject task) {
		JSONObject current = new JSONObject().put("id", task.opt("id")).put("contextId", task.opt("contextId"))
				.put(STATUS, status(task.optJSONObject(STATUS)));
		JSONArray artifacts = task.optJSONArray("artifacts");
		for (int i = 0; artifacts != null && i < artifacts.length(); i++) {
			if (artifacts.optJSONObject(i) != null) {
				current.append("artifacts", artifact(artifacts.getJSONObject(i)));
			}
		}
		return current;
	}

	private static JSONObject statusUpdate(JSONObject update) {
		return new JSONObject().put("taskId", update.opt("taskId")).put("contextId", update.opt("contextId")).put(STATUS,
				status(update.optJSONObject(STATUS)));
	}

	private static JSONObject artifactUpdate(JSONObject update) {
		return new JSONObject().put("taskId", update.opt("taskId")).put("contextId", update.opt("contextId"))
				.put("append", update.optBoolean("append", false))
				.put("artifact", artifact(update.optJSONObject("artifact")));
	}

	private static JSONObject status(JSONObject status) {
		if (status == null) {
			return null;
		}
		// HTTP+JSON wrote it with two l's
		return new JSONObject().put("state", status.optString("state").replaceFirst("(?i)cancelled$", "CANCELED"))
				.put("timestamp", status.opt("timestamp")).put("message", message(status.optJSONObject("message")));
	}

	private static JSONObject message(JSONObject message) {
		return message == null ? null
				: new JSONObject().put("messageId", message.opt("messageId")).put("taskId", message.opt("taskId"))
						.put("contextId", message.opt("contextId")).put(PARTS, parts(message));
	}

	private static JSONObject artifact(JSONObject artifact) {
		return artifact == null ? null
				: new JSONObject().put("artifactId", artifact.opt("artifactId")).put(PARTS, parts(artifact));
	}

	private static JSONArray parts(JSONObject holder) {
		JSONArray parts = holder.optJSONArray(PARTS) != null ? holder.getJSONArray(PARTS) : holder.optJSONArray("content");
		JSONArray current = new JSONArray();
		for (int i = 0; parts != null && i < parts.length(); i++) {
			JSONObject part = parts.optJSONObject(i);
			if (part != null) {
				current.put(part(part));
			}
		}
		return current;
	}

	private static JSONObject part(JSONObject part) {
		JSONObject file = part.optJSONObject("file");
		if (file != null) {
			// Only its name is shown, so its content is not carried along
			return new JSONObject().put("url", file.optString("uri")).put("filename", file.opt("name"));
		}
		JSONObject data = part.optJSONObject("data");
		if (data != null && !part.has(KIND) && data.optJSONObject("data") != null) {
			return new JSONObject().put("data", data.getJSONObject("data"));
		}
		return part;
	}
}
