/*******************************************************************************
 * Copyright (c) 2026 NYRDS. All rights reserved.
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 ******************************************************************************/
package org.luaj.vm2.lib.fiber;

import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaUserdata;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;

/**
 * Cooperative, zero-thread user-space fiber on the JVM heap.
 * <p>
 * A {@code Fiber} owns a heap-allocated stack of {@link CallFrame} activation
 * records plus all bytecode interpreter state, so it can suspend and resume
 * across arbitrary pure-Lua bytecode boundaries without any OS thread.
 * Execution itself is driven by {@link FiberVM} inside a single {@code while}
 * loop; this class is purely the state object surfaced to Lua.
 * <p>
 * Instances are exposed to Lua as userdata carrying the {@code Fiber} itself,
 * so that {@code fiber.resume}, {@code fiber.status} and friends can recover
 * the fiber with {@code checkuserdata(1, Fiber.class)}.
 */
public class Fiber extends LuaUserdata {

	/** Lifecycle states of a fiber. */
	public enum Status { SUSPENDED, RUNNING, DEAD }

	/** Maximum fiber call stack depth, mirroring {@code LuaThread.MAX_CALLSTACK}. */
	public static final int MAX_CALLSTACK = 256;

	/** The Globals environment this fiber executes in. */
	public final Globals globals;

	/** The entry closure of this fiber. */
	public final LuaClosure function;

	/** Current lifecycle state. */
	public Status status;

	/** Heap-allocated call stack of active frames. */
	public CallFrame[] stack;

	/** Number of active frames on {@link #stack}. */
	public int stackTop;

	/** Values returned by the last {@code fiber.yield} inside this fiber. */
	public Varargs yieldValues = LuaValue.NONE;

	/** Values injected back into the resumed frame by {@code fiber.resume}. */
	public Varargs resumeValues = LuaValue.NONE;

	/** Result values produced when the fiber completes. */
	public Varargs result = LuaValue.NONE;

	/** Error message object if the fiber terminated with an uncaught error. */
	public LuaValue error;

	/**
	 * Resume mode used by {@link FiberVM}:
	 * <ul>
	 *   <li>0 = fresh start (push the entry frame)</li>
	 *   <li>1 = resume after {@code fiber.yield} at an {@code OP_CALL}; the
	 *       resume values become the results of the suspended yield call.</li>
	 *   <li>2 = resume after {@code fiber.yield} at an {@code OP_TAILCALL}</li>
	 * </ul>
	 */
	public int resumeMode;

	/** Opcode ({@code Lua.OP_CALL} or {@code Lua.OP_TAILCALL}) of the suspended yield site. */
	public int yieldOpcode;

	/** The interpreter that drives this fiber; set by the library on resume. */
	public FiberVM vm;

	/**
	 * Create a fiber around a Lua closure.
	 *
	 * @param globals the environment the fiber runs in
	 * @param func    the entry function; must be a Lua closure
	 */
	public Fiber(Globals globals, LuaClosure func) {
		super(null);
		this.m_instance = this;
		this.globals = globals;
		this.function = func;
		this.status = Status.SUSPENDED;
		this.stack = new CallFrame[Math.min(16, MAX_CALLSTACK)];
		this.stackTop = 0;
	}

	public String tojstring() {
		return "fiber: " + getStatus();
	}

	/** Return the fiber status as a Lua string value. */
	public String getStatus() {
		switch (status) {
		case SUSPENDED: return "suspended";
		case RUNNING:   return "running";
		default:        return "dead";
		}
	}

	/** Return true if the fiber has not yet started and never yielded. */
	public boolean isInitial() {
		return stackTop == 0;
	}

	/** Release all references held by this fiber so it can be collected. */
	public void clear() {
		stack = null;
		yieldValues = LuaValue.NONE;
		resumeValues = LuaValue.NONE;
		result = LuaValue.NONE;
		error = null;
		vm = null;
	}
}
