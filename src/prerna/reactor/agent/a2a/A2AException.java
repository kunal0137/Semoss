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

/**
 * A call to an external agent that did not work, with a message a person can
 * act on. An error the agent answered with carries its JSON-RPC code.
 */
public final class A2AException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	/** The code of an error the agent did not answer with itself. */
	static final int NO_CODE = 0;

	/** The agent does not know the task, or it is gone. */
	static final int TASK_NOT_FOUND = -32001;
	/** The agent does not do this, such as a message to a task that ended. */
	static final int UNSUPPORTED_OPERATION = -32004;
	/** The agent refused the values sent. */
	static final int INVALID_PARAMS = -32602;
	/** The agent does not know the call. */
	static final int METHOD_NOT_FOUND = -32601;
	/** The agent does not take the request as one. */
	private static final int INVALID_REQUEST = -32600;
	/** The agent does not speak the A2A version of the call. */
	static final int VERSION_NOT_SUPPORTED = -32009;
	/** The agent did not take the sign in: the HTTP status, as A2A has no code for it. */
	static final int SIGN_IN_REFUSED = 401;

	/** The A2A error code, the same for each transport, or {@link #NO_CODE}. */
	private final int code;
	/** Whether the message holds text the agent wrote. */
	private final boolean quotesTheAgent;

	/** An error the agent did not answer with itself. */
	public A2AException(String message) {
		this(message, NO_CODE, null);
	}

	/** An error with what caused it. */
	public A2AException(String message, Throwable cause) {
		this(message, NO_CODE, cause);
	}

	/** An error the agent answered with. */
	A2AException(String message, int code, Throwable cause) {
		super(message, cause);
		this.code = code;
		this.quotesTheAgent = cause instanceof A2AException quoting && quoting.quotesTheAgent;
	}

	/** An error whose message holds text the agent wrote. */
	private A2AException(String message, int code) {
		super(message);
		this.code = code;
		this.quotesTheAgent = true;
	}

	/** An error the agent answered with, with the agent's own words in the message. */
	static A2AException quoting(String message, int code) {
		return new A2AException(message, code);
	}

	/** Whether the message holds text the agent wrote. */
	boolean quotesTheAgent() {
		return quotesTheAgent;
	}

	/**
	 * Whether the agent refused a message for the conversation or the task it
	 * names, before doing any work, so the message can be sent again without them.
	 */
	boolean refusesTheConversation() {
		return code == TASK_NOT_FOUND || code == UNSUPPORTED_OPERATION || code == INVALID_PARAMS;
	}

	/** Whether the agent refused what a message holds, before doing any work. */
	boolean refusesTheValues() {
		return code == INVALID_PARAMS;
	}

	/** Whether the agent did not take the sign in. */
	boolean refusesTheSignIn() {
		return code == SIGN_IN_REFUSED;
	}

	/** Whether the agent does not speak the version and transport of the call. */
	boolean refusesTheProtocol() {
		return code == METHOD_NOT_FOUND || code == INVALID_REQUEST || code == VERSION_NOT_SUPPORTED;
	}

	/** Whether the agent answered in the version and transport of the call. */
	boolean isAnswer() {
		return code != NO_CODE && !refusesTheSignIn() && !refusesTheProtocol();
	}
}
