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

import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.UpValue;
import org.luaj.vm2.Varargs;

/**
 * Heap-allocated activation record for a single Lua function frame executing
 * inside a {@link Fiber}.
 * <p>
 * Unlike the standard LuaJ VM which keeps activation state on the Java call
 * stack (each nested {@link LuaClosure#execute} invocation allocating its own
 * register array), a {@link CallFrame} stores all mutable execution state on
 * the JVM heap so that a fiber can suspend and resume at arbitrary bytecode
 * boundaries without any OS thread.
 */
public class CallFrame {

	/** The closure whose bytecode this frame executes. */
	public final LuaClosure closure;

	/** Register array, sized to {@code closure.p.maxstacksize}. */
	public final LuaValue[] stack;

	/** Current bytecode instruction index. */
	public int pc;

	/** Varargs supplied to this frame (non-null for vararg functions). */
	public Varargs varargs = LuaValue.NONE;

	/** Open upvalues referencing this frame's registers, or null. */
	public UpValue[] openUpvalues;

	/** Transient value of {@code top} from the reference interpreter. */
	public int top;

	/** Transient last-multret varargs from the reference interpreter. */
	public Varargs v = LuaValue.NONE;

	/**
	 * Number of trailing values in {@link #v} that belong to this frame,
	 * matching the reference interpreter's use of {@code top} as
	 * {@code last_result+1}. When no multret value is pending this is 0 and
	 * {@link #v} is ignored (the reference uses {@code NONE} whose {@code narg}
	 * is 0, so the two are equivalent).
	 */
	public int vcount = 0;

	/** First register in the caller where return values must be copied. */
	public int returnBase;

	/** True if the caller expects an open (variable) number of results. */
	public boolean returnOpen;

	/** Number of results to copy when {@link #returnOpen} is false. */
	public int returnCount;

	/** Register holding the function of the currently-suspended yield call. */
	public int yieldBase;

	/** Result expectation (C field) of the currently-suspended yield call. */
	public int yieldC;

	/** Argument count (B field) of the currently-suspended yield call. */
	public int yieldB;

	/**
	 * Create a frame for the given closure.
	 *
	 * @param closure the closure to execute
	 */
	public CallFrame(LuaClosure closure) {
		this.closure = closure;
		int max = closure.p.maxstacksize;
		LuaValue[] stack = new LuaValue[max];
		System.arraycopy(LuaValue.NILS, 0, stack, 0, max);
		this.stack = stack;
		// upvalues are only possible when closures create closures
		this.openUpvalues = closure.p.p.length > 0 ? new UpValue[stack.length] : null;
	}

	/** Return the bytecode array of this frame's prototype. */
	public int[] code() {
		return closure.p.code;
	}

	/** Return the constant table of this frame's prototype. */
	public LuaValue[] k() {
		return closure.p.k;
	}
}
