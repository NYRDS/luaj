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
import org.luaj.vm2.Lua;
import org.luaj.vm2.LuaClosure;
import org.luaj.vm2.LuaError;
import org.luaj.vm2.LuaTable;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.TwoArgFunction;
import org.luaj.vm2.lib.VarArgFunction;

/**
 * Lua library {@code fiber} providing cooperative, zero-thread lightweight
 * fibers on the JVM heap, mirroring the standard {@code coroutine} semantics.
 * <p>
 * The library installs a global table {@code fiber} with the functions
 * {@code create}, {@code resume}, {@code yield}, {@code status} and
 * {@code running}. Unlike {@code coroutine}, fibers never create a
 * {@code java.lang.Thread}: all state lives on the heap inside {@link Fiber}
 * activation records and execution is driven by the {@link FiberVM}
 * trampoline.
 * <p>
 * Fibers support pure Lua bytecode only. Yielding across an opaque Java
 * function boundary fails gracefully with
 * {@code "cannot yield across Java function boundary"}, matching C Lua 5.1
 * semantics. (LuaJ's thread-based {@code coroutine} is more permissive and
 * can suspend across such boundaries because each coroutine owns an OS
 * thread.) In particular:
 * <ul>
 *   <li>yield inside a Java callback such as a {@code table.sort} comparator
 *       or {@code string.gsub} replacement terminates the fiber with the
 *       error above;</li>
 *   <li>yield inside {@code pcall} is caught by {@code pcall} as an ordinary
 *       error and the fiber continues.</li>
 * </ul>
 */
public class FiberLib extends TwoArgFunction {

	/** The currently executing fiber on this thread, or null. */
	public static final ThreadLocal<Fiber> CURRENT_FIBER = new ThreadLocal<Fiber>();

	/** Shared {@code fiber.yield} function instance, used as a fast-path marker. */
	static final yield YIELD = new yield();

	/**
	 * Marker exception used to unwind a {@code fiber.yield} out of Java code.
	 * <p>
	 * Extends {@link org.luaj.vm2.LuaError} so that if a yield signal ever
	 * escapes the fiber interpreter (for example a yield attempted inside a
	 * Java callback such as a {@code table.sort} comparator or
	 * {@code string.gsub} replacement, where the fiber has no way to suspend),
	 * it surfaces to Lua as an ordinary error with a stable message rather than
	 * leaking a Java class name.
	 */
	public static class YieldSignal extends LuaError {
		private static final long serialVersionUID = 1L;
		public YieldSignal() { super("cannot yield across Java function boundary"); }
	}

	private Globals globals;

	/** Perform one-time initialization of the {@code fiber} table. */
	public LuaValue call(LuaValue modname, LuaValue env) {
		globals = env.checkglobals();
		LuaTable fiber = new LuaTable();
		fiber.set("create", new create());
		fiber.set("resume", new resume());
		fiber.set("yield", YIELD);
		fiber.set("status", new status());
		fiber.set("running", new running());
		env.set("fiber", fiber);
		if (!env.get("package").isnil())
			env.get("package").get("loaded").set("fiber", fiber);
		return fiber;
	}

	/** {@code fiber.create(func) -> fiber}. */
	final class create extends VarArgFunction {
		public Varargs invoke(Varargs args) {
			LuaValue f = args.checkvalue(1);
			if (!(f instanceof LuaClosure))
				LuaValue.argerror(1, "function must be a Lua closure");
			return new Fiber(globals, (LuaClosure) f);
		}
	}

	/** {@code fiber.resume(f, ...) -> boolean, ...}. */
	final class resume extends VarArgFunction {
		public Varargs invoke(Varargs args) {
			LuaValue arg1 = args.arg1();
			Fiber f;
			if (arg1 instanceof Fiber) {
				f = (Fiber) arg1;
			} else {
				Object u = args.checkuserdata(1);
				if (!(u instanceof Fiber))
					LuaValue.argerror(1, "fiber expected");
				f = (Fiber) u;
			}
			if (f.status == Fiber.Status.DEAD)
				return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf("cannot resume dead fiber"));
			if (f.status == Fiber.Status.RUNNING)
				return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf("cannot resume running fiber"));

			// stash the resume arguments
			f.resumeValues = args.subargs(2);
			if (f.isInitial())
				f.resumeMode = 0;
			else if (f.yieldOpcode == Lua.OP_TAILCALL)
				f.resumeMode = 2;
			else
				f.resumeMode = 1;
			if (f.vm == null)
				f.vm = new FiberVM(f);

			Fiber previous = CURRENT_FIBER.get();
			CURRENT_FIBER.set(f);
			try {
				f.vm.run();
			} finally {
				if (previous != null)
					CURRENT_FIBER.set(previous);
				else
					CURRENT_FIBER.remove();
			}

			if (f.status == Fiber.Status.SUSPENDED)
				return LuaValue.varargsOf(LuaValue.TRUE, f.yieldValues);
			if (f.status == Fiber.Status.DEAD) {
				if (f.error != null)
					return LuaValue.varargsOf(LuaValue.FALSE, f.error);
				return LuaValue.varargsOf(LuaValue.TRUE, f.result);
			}
			return LuaValue.varargsOf(LuaValue.FALSE, LuaValue.valueOf("fiber in invalid state"));
		}
	}

	/** {@code fiber.yield(...) -> ...}. */
	static final class yield extends VarArgFunction {
		public Varargs invoke(Varargs args) {
			Fiber f = CURRENT_FIBER.get();
			if (f == null)
				throw new org.luaj.vm2.LuaError("cannot yield outside of a fiber");
			f.yieldValues = args;
			// note: do NOT set status here. The fiber interpreter's OP_CALL
			// fast-path sets SUSPENDED when it intercepts the yield; when this
			// function is reached through the standard VM (e.g. yield inside a
			// pcall, table.sort comparator, or string.gsub callback), the
			// YieldSignal is either caught by pcall as an ordinary LuaError or
			// propagates to FiberVM.run() which marks the fiber dead.
			throw new YieldSignal();
		}
	}

	/**
	 * Throw a yield signal while executing inside Java code that cannot
	 * suspend. Used by the fiber interpreter when a yield is detected at a
	 * point where the fiber has no heap frame to suspend.
	 */
	static LuaError cannotYieldAcrossJava() {
		return new LuaError("cannot yield across Java function boundary");
	}

	/** {@code fiber.status(f) -> string}. */
	final class status extends VarArgFunction {
		public Varargs invoke(Varargs args) {
			Object u = args.checkuserdata(1);
			if (!(u instanceof Fiber))
				LuaValue.argerror(1, "fiber expected");
			return LuaValue.valueOf(((Fiber) u).getStatus());
		}
	}

	/** {@code fiber.running() -> fiber | nil}. */
	final class running extends VarArgFunction {
		public Varargs invoke(Varargs args) {
			Fiber f = CURRENT_FIBER.get();
			return f != null ? (LuaValue) f : LuaValue.NIL;
		}
	}
}
