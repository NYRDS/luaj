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

import org.luaj.vm2.Buffer;
import org.luaj.vm2.Lua;
import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaFunction;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.UpValue;
import org.luaj.vm2.Upvaldesc;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.LibFunction;

/**
 * Non-recursive trampoline bytecode interpreter for {@link Fiber}s.
 * <p>
 * This is a direct port of {@link LuaClosure#execute} adapted to run against
 * heap-allocated {@link CallFrame} records instead of the Java call stack:
 * <ul>
 *   <li>{@code OP_CALL}/{@code OP_TAILCALL} on a {@link LuaClosure} pushes a
 *       new {@link CallFrame} onto the fiber's heap stack instead of recursing.</li>
 *   <li>{@code OP_CALL} on a Java {@link LuaFunction} invokes it directly. If
 *       the Java function is {@code fiber.yield}, the fiber is suspended by
 *       breaking out of the loop.</li>
 *   <li>{@code OP_RETURN} pops the current frame and copies results into the
 *       calling frame, or finalizes the fiber when the stack empties.</li>
 * </ul>
 * No {@code java.lang.Thread} is ever created: the whole run is one
 * {@code while} loop on the caller's Java thread.
 * <p>
 * The transient multret state ({@code top}, {@code v}, {@code vcount}) is kept
 * in the {@link CallFrame} itself and always read from the frame so that
 * per-instruction state can never go stale across the frame-switch points.
 */
public class FiberVM {

	/** The fiber being interpreted. */
	public final Fiber fiber;

	/**
	 * Create the interpreter for a fiber.
	 * @param fiber the fiber to drive
	 */
	public FiberVM(Fiber fiber) {
		this.fiber = fiber;
	}

	// ------------------------------------------------------------------
	// trampoline control
	// ------------------------------------------------------------------

	/** The active (deepest) frame. */
	public CallFrame currentFrame() {
		return fiber.stack[fiber.stackTop - 1];
	}

	/** Push a fresh frame for the given closure, binding parameters. */
	public CallFrame pushFrame(LuaClosure closure, Varargs args) {
		if (fiber.stackTop >= fiber.stack.length) {
			if (fiber.stack.length >= Fiber.MAX_CALLSTACK)
				throw new LuaError("fiber stack overflow");
			CallFrame[] grown = new CallFrame[Math.min(fiber.stack.length * 2, Fiber.MAX_CALLSTACK)];
			System.arraycopy(fiber.stack, 0, grown, 0, fiber.stack.length);
			fiber.stack = grown;
		}
		CallFrame frame = new CallFrame(closure);
		int numparams = closure.p.numparams;
		LuaValue[] stack = frame.stack;
		for (int i = 0; i < numparams; ++i)
			stack[i] = args.arg(i + 1);
		frame.varargs = closure.p.is_vararg != 0 ? args.subargs(numparams + 1) : LuaValue.NONE;
		frame.pc = 0;
		frame.top = 0;
		frame.v = LuaValue.NONE;
		frame.vcount = 0;
		fiber.stack[fiber.stackTop++] = frame;
		if (fiber.globals.debuglib != null)
			fiber.globals.debuglib.onCall(closure, frame.varargs, stack);
		return frame;
	}

	/** Create a frame for a tail call, reusing the caller's slot. */
	private CallFrame makeFrame(LuaClosure closure, Varargs args) {
		CallFrame frame = new CallFrame(closure);
		int numparams = closure.p.numparams;
		LuaValue[] stack = frame.stack;
		for (int i = 0; i < numparams; ++i)
			stack[i] = args.arg(i + 1);
		frame.varargs = closure.p.is_vararg != 0 ? args.subargs(numparams + 1) : LuaValue.NONE;
		frame.pc = 0;
		frame.top = 0;
		frame.v = LuaValue.NONE;
		frame.vcount = 0;
		return frame;
	}

	/** Pop and discard the current frame, closing any open upvalues. */
	public void popFrame() {
		CallFrame frame = fiber.stack[--fiber.stackTop];
		fiber.stack[fiber.stackTop] = null;
		if (frame.openUpvalues != null)
			for (int u = frame.openUpvalues.length; --u >= 0;)
				if (frame.openUpvalues[u] != null)
					frame.openUpvalues[u].close();
		if (fiber.globals.debuglib != null)
			fiber.globals.debuglib.onReturn();
	}

	// ------------------------------------------------------------------
	// call resolution
	// ------------------------------------------------------------------

	/**
	 * Resolve a callable value to the function to invoke, honoring the
	 * {@code __call} metamethod exactly like {@code LuaValue.invoke}.
	 *
	 * @param func the value at the function register
	 * @return the function to call
	 * @throws LuaError if the value is not callable and has no {@code __call}
	 */
	private LuaValue resolveCallable(LuaValue func) {
		if (func instanceof LuaFunction)
			return func;
		LuaValue mtf = func.metatag(LuaValue.CALL);
		if (!mtf.isnil())
			return mtf;
		throw new LuaError("attempt to call a " + func.typename() + " value");
	}

	// ------------------------------------------------------------------
	// result handling
	// ------------------------------------------------------------------

	/** Copy up to {@code n} results from {@code r} into {@code dest} starting at {@code offset}. */
	private static void copyResults(Varargs r, LuaValue[] dest, int offset, int n) {
		for (int i = 0; i < n; ++i)
			dest[offset + i] = r.arg(i + 1);
	}

	// ------------------------------------------------------------------
	// the main loop
	// ------------------------------------------------------------------

	/**
	 * Run the fiber until it suspends via {@code fiber.yield} or completes.
	 * <p>
	 * On entry {@code fiber.resumeValues} holds the arguments to feed to the
	 * entry function (first resume) or to the suspended {@code fiber.yield}
	 * (subsequent resumes). On exit:
	 * <ul>
	 *   <li>{@code fiber.status == SUSPENDED}: {@link #fiber#yieldValues} holds
	 *       the values yielded to the host.</li>
	 *   <li>{@code fiber.status == DEAD} with no error: {@link #fiber#result}
	 *       holds the final return values.</li>
	 *   <li>{@code fiber.status == DEAD} with error set: the fiber died with an
	 *       uncaught {@link LuaError} whose message is in {@link #fiber#error}.</li>
	 * </ul>
	 */
	public void run() {
		Varargs resumeValues = fiber.resumeValues;
		fiber.resumeValues = LuaValue.NONE;
		int resumeMode = fiber.resumeMode;
		fiber.resumeMode = 0;
		fiber.status = Fiber.Status.RUNNING;

		if (fiber.stackTop == 0) {
			pushFrame(fiber.function, resumeValues);
		} else if (resumeMode == 1) {
			// resume after fiber.yield at an OP_CALL: materialize the resume
			// values as the results of the suspended yield call.
			CallFrame frame = currentFrame();
			int a = frame.yieldBase;
			int nres = frame.yieldC;
			LuaValue[] stack = frame.stack;
			if (nres > 0) {
				copyResults(resumeValues, stack, a, nres - 1);
				frame.v = LuaValue.NONE;
				frame.vcount = 0;
			} else {
				frame.top = a + resumeValues.narg();
				frame.v = resumeValues.dealias();
				frame.vcount = resumeValues.narg();
			}
		} else if (resumeMode == 2) {
			// resume after fiber.yield at an OP_TAILCALL: the tail call is the
			// frame's final expression, so the resume values are its results.
			Varargs r = resumeValues;
			if (fiber.stackTop == 1) {
				popFrame();
				fiber.result = r;
				fiber.status = Fiber.Status.DEAD;
				return;
			}
			CallFrame frame = currentFrame();
			CallFrame parent = fiber.stack[fiber.stackTop - 2];
			finishCall(r, frame, parent);
			popFrame();
			// continue in the parent frame
		}

		boolean debugLib = fiber.globals.debuglib != null;
		try {
			while (fiber.status == Fiber.Status.RUNNING) {
				CallFrame frame = currentFrame();
				LuaClosure closure = frame.closure;
				int[] code = frame.code();
				LuaValue[] k = frame.k();
				LuaValue[] stack = frame.stack;
				UpValue[] upvalues = closure.upValues;
				UpValue[] openups = frame.openUpvalues;
				int i, a, b, c, pc = frame.pc;
				LuaValue o;

				for (;;) {
					if (debugLib)
						fiber.globals.debuglib.onInstruction(pc, frame.v, frame.top);
					i = code[pc];
					a = (i >> 6) & 0xff;
					switch (i & 0x3f) {

					case Lua.OP_MOVE:
						stack[a] = stack[i >>> 23];
						break;

					case Lua.OP_LOADK:
						stack[a] = k[i >>> 14];
						break;

					case Lua.OP_LOADKX:
						++pc;
						i = code[pc];
						if ((i & 0x3f) != Lua.OP_EXTRAARG) {
							int op = i & 0x3f;
							throw new LuaError("OP_EXTRAARG expected after OP_LOADKX, got " + op);
						}
						stack[a] = k[i >>> 6];
						break;

					case Lua.OP_LOADBOOL:
						stack[a] = (i >>> 23) != 0 ? LuaValue.TRUE : LuaValue.FALSE;
						if ((i & (0x1ff << 14)) != 0)
							++pc;
						break;

					case Lua.OP_LOADNIL:
						for (b = i >>> 23; b-- >= 0;)
							stack[a++] = LuaValue.NIL;
						break;

					case Lua.OP_GETUPVAL:
						stack[a] = upvalues[i >>> 23].getValue();
						break;

					case Lua.OP_GETTABUP:
						stack[a] = upvalues[i >>> 23].getValue().get((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_GETTABLE:
						stack[a] = stack[i >>> 23].get((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_SETTABUP:
						upvalues[a].getValue().set(
							(b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b],
							(c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_SETUPVAL:
						upvalues[i >>> 23].setValue(stack[a]);
						break;

					case Lua.OP_SETTABLE:
						stack[a].set(
							(b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b],
							(c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_NEWTABLE:
						stack[a] = new LuaTable(i >>> 23, (i >> 14) & 0x1ff);
						break;

					case Lua.OP_SELF:
						stack[a + 1] = (o = stack[i >>> 23]);
						stack[a] = o.get((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_ADD:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.add((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_SUB:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.sub((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_MUL:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.mul((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_DIV:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.div((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_MOD:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.mod((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_POW:
						stack[a] = ((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.pow((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]);
						break;

					case Lua.OP_UNM:
						stack[a] = stack[i >>> 23].neg();
						break;

					case Lua.OP_NOT:
						stack[a] = stack[i >>> 23].not();
						break;

					case Lua.OP_LEN:
						stack[a] = stack[i >>> 23].len();
						break;

					case Lua.OP_CONCAT:
						b = i >>> 23;
						c = (i >> 14) & 0x1ff;
						if (c > b + 1) {
							Buffer sb = stack[c].buffer();
							while (--c >= b)
								sb.concatTo(stack[c]);
							stack[a] = sb.value();
						} else {
							stack[a] = stack[c - 1].concat(stack[c]);
						}
						break;

					case Lua.OP_JMP:
						pc += (i >>> 14) - 0x1ffff;
						if (a > 0) {
							for (--a, b = openups.length; --b >= 0;)
								if (openups[b] != null && openups[b].index() >= a) {
									openups[b].close();
									openups[b] = null;
								}
						}
						break;

					case Lua.OP_EQ:
						if (((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.eq_b((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]) != (a != 0))
							++pc;
						break;

					case Lua.OP_LT:
						if (((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.lt_b((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]) != (a != 0))
							++pc;
						break;

					case Lua.OP_LE:
						if (((b = i >>> 23) > 0xff ? k[b & 0x0ff] : stack[b])
							.lteq_b((c = (i >> 14) & 0x1ff) > 0xff ? k[c & 0x0ff] : stack[c]) != (a != 0))
							++pc;
						break;

					case Lua.OP_TEST:
						if (stack[a].toboolean() != ((i & (0x1ff << 14)) != 0))
							++pc;
						break;

					case Lua.OP_TESTSET:
						if ((o = stack[i >>> 23]).toboolean() != ((i & (0x1ff << 14)) != 0))
							++pc;
						else
							stack[a] = o;
						break;

					case Lua.OP_CALL: {
						LuaValue func = stack[a];
						int nargs = i >>> 23;
						Varargs callArgs;
						if (nargs == 0) {
							// use previous top: registers [a+1, top-vcount) plus v
							int base = a + 1;
							int n = frame.top - frame.vcount - base;
							callArgs = n > 0
								? LuaValue.varargsOf(stack, base, n, frame.v)
								: frame.v;
						} else {
							callArgs = LuaValue.varargsOf(stack, a + 1, nargs - 1);
						}
						LuaValue callable = resolveCallable(func);
						if (callable instanceof LuaClosure) {
							// the __call metamethod receives the callable object first
							if (callable != func)
								callArgs = LuaValue.varargsOf(func, callArgs);
							// mark the call site for resume injection: the caller
							// continues at the instruction after this CALL
							frame.pc = pc + 1;
							CallFrame callee = pushFrame((LuaClosure) callable, callArgs);
							// bind this call's return expectations into the CALLEE
							callee.returnBase = a;
							callee.returnOpen = ((i >> 14) & 0x1ff) == 0;
							callee.returnCount = (i >> 14) & 0x1ff;
							// switch to the new frame
							frame = callee;
							closure = frame.closure;
							code = frame.code();
							k = frame.k();
							stack = frame.stack;
							upvalues = closure.upValues;
							openups = frame.openUpvalues;
							pc = 0;
							continue;
						}
						if (callable == FiberLib.YIELD) {
							// fast-path fiber.yield: suspend without an exception
							if (callable != func)
								callArgs = LuaValue.varargsOf(func, callArgs);
							fiber.yieldValues = callArgs;
							fiber.status = Fiber.Status.SUSPENDED;
							frame.yieldBase = a;
							frame.yieldC = (i >> 14) & 0x1ff;
							frame.yieldB = nargs;
							fiber.yieldOpcode = Lua.OP_CALL;
							frame.pc = pc + 1;
							return;
						}
						if (callable != func)
							callArgs = LuaValue.varargsOf(func, callArgs);
						// A YieldSignal reaching this point is always a yield
						// attempted from inside a nested Java callback (e.g. a
						// table.sort comparator or string.gsub replacement),
						// because a direct fiber.yield call is intercepted by
						// the fast-path above. Such a yield cannot suspend the
						// fiber, so let it propagate to run()'s handler which
						// marks the fiber dead with a clean message.
						Varargs r = invokeJava(callable, callArgs);
						int nres = (i >> 14) & 0x1ff;
						if (nres > 0) {
							copyResults(r, stack, a, nres - 1);
							frame.v = LuaValue.NONE;
							frame.vcount = 0;
						} else {
							frame.top = a + r.narg();
							frame.v = r.dealias();
							frame.vcount = r.narg();
						}
						break;
					}

					case Lua.OP_TAILCALL: {
						LuaValue func = stack[a];
						int nargs = i >>> 23;
						Varargs callArgs;
						if (nargs == 0) {
							int base = a + 1;
							int n = frame.top - frame.vcount - base;
							callArgs = n > 0
								? LuaValue.varargsOf(stack, base, n, frame.v)
								: frame.v;
						} else {
							callArgs = LuaValue.varargsOf(stack, a + 1, nargs - 1);
						}
						LuaValue callable = resolveCallable(func);
						if (callable instanceof LuaClosure) {
							if (callable != func)
								callArgs = LuaValue.varargsOf(func, callArgs);
							// reuse this frame's slot for the tail-called closure;
							// the tail call propagates this frame's return expectations
							CallFrame next = makeFrame((LuaClosure) callable, callArgs);
							next.returnBase = frame.returnBase;
							next.returnOpen = frame.returnOpen;
							next.returnCount = frame.returnCount;
							popFrame();
							fiber.stack[fiber.stackTop++] = next;
							if (debugLib)
								fiber.globals.debuglib.onCall(next.closure, next.varargs, next.stack);
							frame = next;
							closure = frame.closure;
							code = frame.code();
							k = frame.k();
							stack = frame.stack;
							upvalues = closure.upValues;
							openups = frame.openUpvalues;
							pc = 0;
							continue;
						}
						if (callable == FiberLib.YIELD) {
							// fast-path fiber.yield at a tail call
							if (callable != func)
								callArgs = LuaValue.varargsOf(func, callArgs);
							fiber.yieldValues = callArgs;
							fiber.status = Fiber.Status.SUSPENDED;
							frame.yieldBase = a;
							frame.yieldC = (i >> 14) & 0x1ff;
							frame.yieldB = nargs;
							fiber.yieldOpcode = Lua.OP_TAILCALL;
							frame.pc = pc + 1;
							return;
						}
						if (callable != func)
							callArgs = LuaValue.varargsOf(func, callArgs);
						// same as OP_CALL: a YieldSignal here is a transitive
						// yield from a Java callback; let it kill the fiber
						Varargs r = invokeJava(callable, callArgs);
						// the tail call replaces this frame: propagate results to caller
						if (fiber.stackTop == 1) {
							popFrame();
							fiber.result = r;
							fiber.status = Fiber.Status.DEAD;
							return;
						}
						CallFrame parent = fiber.stack[fiber.stackTop - 2];
						finishCall(r, frame, parent);
						popFrame();
						frame = parent;
						closure = frame.closure;
						code = frame.code();
						k = frame.k();
						stack = frame.stack;
						upvalues = closure.upValues;
						openups = frame.openUpvalues;
						pc = frame.pc;
						continue;
					}

					case Lua.OP_RETURN: {
						b = i >>> 23;
						Varargs r;
						switch (b) {
						case 0:
							// return up to top: registers [a, top-vcount) plus v
							r = returnUpToTop(frame, a);
							break;
						case 1:
							r = LuaValue.NONE;
							break;
						case 2:
							r = stack[a];
							break;
						default:
							r = LuaValue.varargsOf(stack, a, b - 1);
							break;
						}
						if (fiber.stackTop == 1) {
							popFrame();
							fiber.result = r;
							fiber.status = Fiber.Status.DEAD;
							return;
						}
						CallFrame parent = fiber.stack[fiber.stackTop - 2];
						finishCall(r, frame, parent);
						popFrame();
						frame = parent;
						closure = frame.closure;
						code = frame.code();
						k = frame.k();
						stack = frame.stack;
						upvalues = closure.upValues;
						openups = frame.openUpvalues;
						pc = frame.pc;
						continue;
					}

					case Lua.OP_FORLOOP: {
						LuaValue limit = stack[a + 1];
						LuaValue step = stack[a + 2];
						LuaValue idx = stack[a].add(step);
						if (step.gt_b(0) ? idx.lteq_b(limit) : idx.gteq_b(limit)) {
							stack[a] = idx;
							stack[a + 3] = idx;
							pc += (i >>> 14) - 0x1ffff;
						}
						break;
					}

					case Lua.OP_FORPREP: {
						LuaValue init = stack[a].checknumber("'for' initial value must be a number");
						LuaValue limit = stack[a + 1].checknumber("'for' limit must be a number");
						LuaValue step = stack[a + 2].checknumber("'for' step must be a number");
						stack[a] = init.sub(step);
						stack[a + 1] = limit;
						stack[a + 2] = step;
						pc += (i >>> 14) - 0x1ffff;
						break;
					}

					case Lua.OP_TFORCALL: {
						// R(A+3)..R(A+2+C) := R(A)(R(A+1), R(A+2))
						LuaValue iter = stack[a];
						int nres = (i >> 14) & 0x1ff;
						Varargs callArgs = LuaValue.varargsOf(stack[a + 1], stack[a + 2]);
						LuaValue callable = resolveCallable(iter);
						if (callable instanceof LuaClosure) {
							if (callable != iter)
								callArgs = LuaValue.varargsOf(iter, callArgs);
							// the iterator is Lua bytecode: push a fiber frame so a
							// fiber.yield inside the iterator can suspend, exactly
							// like OP_CALL. The results are fixed-arity: C values
							// copied into R(A+3)..R(A+2+C) (finishCall copies
							// returnCount-1 values, so request C+1).
							frame.pc = pc + 1;
							CallFrame callee = pushFrame((LuaClosure) callable, callArgs);
							callee.returnBase = a + 3;
							callee.returnOpen = false;
							callee.returnCount = nres + 1;
							frame = callee;
							closure = frame.closure;
							code = frame.code();
							k = frame.k();
							stack = frame.stack;
							upvalues = closure.upValues;
							openups = frame.openUpvalues;
							pc = 0;
							continue;
						}
						if (callable != iter)
							callArgs = LuaValue.varargsOf(iter, callArgs);
						Varargs itv = invokeJava(callable, callArgs);
						while (--nres >= 0)
							stack[a + 3 + nres] = itv.arg(nres + 1);
						frame.v = LuaValue.NONE;
						frame.vcount = 0;
						break;
					}

					case Lua.OP_TFORLOOP:
						if (!stack[a + 1].isnil()) {
							stack[a] = stack[a + 1];
							pc += (i >>> 14) - 0x1ffff;
						}
						break;

					case Lua.OP_SETLIST: {
						if ((c = (i >> 14) & 0x1ff) == 0)
							c = code[++pc];
						int offset = (c - 1) * Lua.LFIELDS_PER_FLUSH;
						o = stack[a];
						if ((b = i >>> 23) == 0) {
							b = frame.top - a - 1;
							int m = b - frame.vcount;
							int j = 1;
							for (; j <= m; j++)
								o.set(offset + j, stack[a + j]);
							for (; j <= b; j++)
								o.set(offset + j, frame.v.arg(j - m));
						} else {
							o.presize(offset + b);
							for (int j = 1; j <= b; j++)
								o.set(offset + j, stack[a + j]);
						}
						break;
					}

					case Lua.OP_CLOSURE: {
						org.luaj.vm2.Prototype newp = closure.p.p[i >>> 14];
						LuaClosure ncl = new LuaClosure(newp, fiber.globals);
						Upvaldesc[] uv = newp.upvalues;
						for (int j = 0, nup = uv.length; j < nup; ++j) {
							if (uv[j].instack)
								ncl.upValues[j] = findupval(stack, uv[j].idx, openups);
							else
								ncl.upValues[j] = upvalues[uv[j].idx];
						}
						stack[a] = ncl;
						break;
					}

					case Lua.OP_VARARG:
						b = i >>> 23;
						if (b == 0) {
							frame.top = a + (b = frame.varargs.narg());
							frame.v = frame.varargs;
							frame.vcount = frame.varargs.narg();
						} else {
							for (int j = 1; j < b; ++j)
								stack[a + j - 1] = frame.varargs.arg(j);
						}
						break;

					case Lua.OP_EXTRAARG:
						throw new IllegalArgumentException("Unexecutable opcode: OP_EXTRAARG");

					default:
						throw new IllegalArgumentException("Illegal opcode: " + (i & 0x3f));
					}
					++pc;
					if (fiber.status != Fiber.Status.RUNNING) {
						frame.pc = pc;
						break;
					}
				}
			}
		} catch (LuaError le) {
			fiber.status = Fiber.Status.DEAD;
			fiber.error = le.getMessageObject() != null
				? le.getMessageObject()
				: LuaValue.valueOf(le.getMessage() != null ? le.getMessage() : "vm error");
			drainFrames();
		} catch (Exception e) {
			fiber.status = Fiber.Status.DEAD;
			fiber.error = LuaValue.valueOf(e.getMessage() != null ? e.getMessage() : e.toString());
			drainFrames();
		}
	}

	/** Invoke a Java function from inside the fiber, preserving direct dispatch. */
	private Varargs invokeJava(LuaValue callable, Varargs callArgs) {
		LuaFunction f = callable.checkfunction();
		if (f instanceof LibFunction)
			return ((LibFunction) f).invoke(callArgs);
		return f.invoke(callArgs);
	}

	/** Discard remaining frames after an error, notifying the debug library. */
	private void drainFrames() {
		while (fiber.stackTop > 0)
			popFrame();
	}

	/** Implement {@code OP_RETURN} with {@code B == 0}: values from top down to a, plus pending varargs. */
	private static Varargs returnUpToTop(CallFrame frame, int a) {
		int nreg = frame.top - frame.vcount - a;
		if (frame.vcount == 0)
			return nreg <= 0 ? LuaValue.NONE : LuaValue.varargsOf(frame.stack, a, nreg);
		if (nreg <= 0)
			return frame.v;
		return LuaValue.varargsOf(frame.stack, a, nreg, frame.v);
	}

	/** Copy results from a completed callee frame into the caller's registers. */
	private void finishCall(Varargs r, CallFrame callee, CallFrame parent) {
		if (callee.returnOpen) {
			parent.top = callee.returnBase + r.narg();
			parent.v = r.dealias();
			parent.vcount = r.narg();
		} else {
			copyResults(r, parent.stack, callee.returnBase, callee.returnCount - 1);
			parent.v = LuaValue.NONE;
			parent.vcount = 0;
		}
	}

	private UpValue findupval(LuaValue[] stack, short idx, UpValue[] openups) {
		final int n = openups.length;
		for (int i = 0; i < n; ++i)
			if (openups[i] != null && openups[i].index() == idx)
				return openups[i];
		for (int i = 0; i < n; ++i)
			if (openups[i] == null)
				return openups[i] = new UpValue(stack, idx);
		throw new LuaError("No space for upvalue");
	}
}
