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

import junit.framework.TestCase;

import org.luaj.vm2.Globals;
import org.luaj.vm2.LuaValue;
import org.luaj.vm2.Varargs;
import org.luaj.vm2.lib.jse.JsePlatform;

/**
 * Verification suite for the zero-thread {@code fiber} library.
 * <p>
 * Runs the five required scenario groups: basic yield/resume roundtrip,
 * deep nested Lua call stacks with yield, generator/iterator semantics,
 * a 100,000-fiber high-scale stress test that must create no OS threads and
 * complete quickly, and negative/edge cases.
 */
public class FiberTest extends TestCase {

	Globals globals;

	@Override
	protected void setUp() throws Exception {
		super.setUp();
		globals = JsePlatform.standardGlobals();
		globals.load(new FiberLib());
	}

	private Varargs run(String script) {
		return globals.load(script, "fibertest").invoke();
	}

	private void runScript(String script) {
		run(script);
	}

	// ------------------------------------------------------------------
	// Test 1: Basic yield & resume roundtrip
	// ------------------------------------------------------------------

	public void testBasicYieldResumeRoundtrip() {
		runScript(
			"local f = fiber.create(function(a, b)\n" +
			"    local c = fiber.yield(a + b)\n" +
			"    return c * 2\n" +
			"end)\n" +
			"local ok, sum = fiber.resume(f, 10, 20)\n" +
			"assert(ok and sum == 30, 'Yield failed')\n" +
			"assert(fiber.status(f) == 'suspended')\n" +
			"\n" +
			"local ok2, res = fiber.resume(f, 5)\n" +
			"assert(ok2 and res == 10, 'Final resume failed')\n" +
			"assert(fiber.status(f) == 'dead')\n");
	}

	// ------------------------------------------------------------------
	// Test 2: Deep call stack yield (nested Lua calls)
	// ------------------------------------------------------------------

	public void testDeepCallStackYield() {
		runScript(
			"local function level(n)\n" +
			"    if n == 0 then\n" +
			"        local v = fiber.yield('at bottom')\n" +
			"        return v * 2\n" +
			"    end\n" +
			"    return level(n - 1) + 1\n" +
			"end\n" +
			"local f = fiber.create(function()\n" +
			"    return level(10)\n" +
			"end)\n" +
			"local ok, msg = fiber.resume(f)\n" +
			"assert(ok and msg == 'at bottom', 'deep yield failed: ' .. tostring(msg))\n" +
			"assert(fiber.status(f) == 'suspended')\n" +
			"local ok2, res = fiber.resume(f, 100)\n" +
			"assert(ok2 and res == 2 * 100 + 10, 'deep resume failed: ' .. tostring(res))\n" +
			"assert(fiber.status(f) == 'dead')\n");
	}

	// ------------------------------------------------------------------
	// Test 3: Generator / iterator (Fibonacci, 1000 steps)
	// ------------------------------------------------------------------

	public void testGeneratorFibonacci1000Steps() {
		runScript(
			"local function fib()\n" +
			"    local a, b = 0, 1\n" +
			"    while true do\n" +
			"        fiber.yield(a)\n" +
			"        a, b = b, a + b\n" +
			"    end\n" +
			"end\n" +
			"local f = fiber.create(fib)\n" +
			"local prev = 0\n" +
			"local cur = 1\n" +
			"for i = 1, 1000 do\n" +
			"    local ok, v = fiber.resume(f)\n" +
			"    assert(ok, 'generator failed')\n" +
			"    assert(v == prev, 'fib mismatch at ' .. i)\n" +
			"    prev, cur = cur, prev + cur\n" +
			"end\n" +
			"assert(fiber.status(f) == 'suspended')\n");
	}

	// ------------------------------------------------------------------
	// Test 4: High-scale stress test (zero-thread proof)
	// ------------------------------------------------------------------

	public void testHighScaleStressZeroThreads() {
		int before = Thread.activeCount();
		Varargs r = run(
			"local fibers = {}\n" +
			"for i = 1, 100000 do\n" +
			"    fibers[i] = fiber.create(function(x)\n" +
			"        fiber.yield(x + 1)\n" +
			"        return x * 2\n" +
			"    end)\n" +
			"end\n" +
			"local total = 0\n" +
			"for i = 1, 100000 do\n" +
			"    local ok, v = fiber.resume(fibers[i], i)\n" +
			"    assert(ok and v == i + 1, 'first resume failed at ' .. i)\n" +
			"    local ok2, v2 = fiber.resume(fibers[i], i)\n" +
			"    assert(ok2 and v2 == i * 2, 'second resume failed at ' .. i)\n" +
			"    total = total + v2\n" +
			"end\n" +
			"return total\n");
		int after = Thread.activeCount();
		assertEquals("fiber creation must not spawn OS threads", before, after);
		assertEquals("sum of 2*i for i=1..100000 = 10000100000",
				10000100000L, r.arg1().tolong());
	}

	// ------------------------------------------------------------------
	// Test 5: Negative / edge cases
	// ------------------------------------------------------------------

	public void testYieldOutsideFiberThrows() {
		try {
			run("fiber.yield(1)");
			fail("yield outside fiber must throw");
		} catch (org.luaj.vm2.LuaError e) {
			assertTrue("unexpected message: " + e.getMessage(),
				e.getMessage().contains("cannot yield outside of a fiber"));
		}
	}

	public void testResumeDeadFiberReturnsFalse() {
		runScript(
			"local f = fiber.create(function() return 1 end)\n" +
			"local ok = fiber.resume(f)\n" +
			"assert(ok)\n" +
			"local ok2, msg = fiber.resume(f)\n" +
			"assert(ok2 == false, 'resume of dead fiber must be false')\n" +
			"assert(msg == 'cannot resume dead fiber', 'wrong message: ' .. tostring(msg))\n");
	}

	public void testUnhandledErrorInFiber() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    error('boom')\n" +
			"end)\n" +
			"local ok, msg = fiber.resume(f)\n" +
			"assert(ok == false, 'error must be reported')\n" +
			"assert(tostring(msg):find('boom') ~= nil, 'wrong error message: ' .. tostring(msg))\n" +
			"assert(fiber.status(f) == 'dead', 'fiber must be dead after error')\n");
	}

	// ------------------------------------------------------------------
	// additional sanity: running() and create() type checking
	// ------------------------------------------------------------------

	public void testRunningIsNilOutside() {
		runScript("assert(fiber.running() == nil, 'running must be nil outside a fiber')");
	}

	public void testRunningInsideFiber() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local r = fiber.running()\n" +
			"    assert(r ~= nil and r == f, 'running must return the fiber')\n" +
			"    fiber.yield()\n" +
			"end)\n" +
			"fiber.resume(f)\n" +
			"fiber.resume(f)\n");
	}

	public void testCreateRejectsNonClosure() {
		try {
			run("fiber.create(print)");
			fail("create with non-closure must throw");
		} catch (org.luaj.vm2.LuaError e) {
			// expected
		}
	}

	// ------------------------------------------------------------------
	// regression: multret / vararg state must survive yields (review fixes)
	// ------------------------------------------------------------------

	public void testVarargEllipsisSurvivesYield() {
		runScript(
			"local f = fiber.create(function(...)\n" +
			"    local a, b, c = ...\n" +
			"    fiber.yield(1)\n" +
			"    return a, b, c\n" +
			"end)\n" +
			"local ok = fiber.resume(f, 10, 20, 30)\n" +
			"assert(ok)\n" +
			"local ok2, x, y, z = fiber.resume(f)\n" +
			"assert(ok2 and x == 10 and y == 20 and z == 30, 'vararg lost across yield')\n");
	}

	public void testMultretFromJavaCallSurvivesYield() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local a, b = string.find('abc', 'b')\n" +
			"    fiber.yield()\n" +
			"    return a, b\n" +
			"end)\n" +
			"fiber.resume(f)\n" +
			"local ok, a, b = fiber.resume(f)\n" +
			"assert(ok and a == 2 and b == 2, 'multret from Java call corrupted: '..tostring(a)..','..tostring(b))\n");
	}

	public void testReturnEllipsisInNestedCall() {
		runScript(
			"local function id(...) return ... end\n" +
			"local f = fiber.create(function()\n" +
			"    local a, b, c = id(1, 2, 3)\n" +
			"    fiber.yield()\n" +
			"    return a, b, c\n" +
			"end)\n" +
			"fiber.resume(f)\n" +
			"local ok, a, b, c = fiber.resume(f)\n" +
			"assert(ok and a == 1 and b == 2 and c == 3, 'id(...) return ... corrupted')\n");
	}

	// ------------------------------------------------------------------
	// regression: __call metamethod (review fixes)
	// ------------------------------------------------------------------

	public void testCallMetamethodOnTable() {
		runScript(
			"local t = setmetatable({}, { __call = function(self, x) return x * 3 end })\n" +
			"local f = fiber.create(function()\n" +
			"    local v = t(5)\n" +
			"    fiber.yield()\n" +
			"    return v\n" +
			"end)\n" +
			"fiber.resume(f)\n" +
			"local ok, v = fiber.resume(f)\n" +
			"assert(ok and v == 15, '__call metamethod broken: '..tostring(v))\n");
	}

	// ------------------------------------------------------------------
	// regression: yield across Java boundaries (review fixes)
	// ------------------------------------------------------------------

	public void testYieldInsidePcallIsCaughtAsError() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local ok, err = pcall(function() fiber.yield(1) end)\n" +
			"    return ok == false and tostring(err):find('cannot yield across') ~= nil and 'done'\n" +
			"end)\n" +
			"local r1, v = fiber.resume(f)\n" +
			"assert(r1 and v == 'done', 'pcall-yield must be caught, fiber continues')\n" +
			"assert(fiber.status(f) == 'dead')\n");
	}

	public void testYieldInsideTableSortDiesCleanly() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local t = {3, 1, 2}\n" +
			"    table.sort(t, function(a, b) fiber.yield('sort') return a < b end)\n" +
			"    return 'sorted'\n" +
			"end)\n" +
			"local ok, msg = fiber.resume(f)\n" +
			"assert(ok == false, 'yield in sort must fail')\n" +
			"assert(fiber.status(f) == 'dead', 'fiber must be dead')\n" +
			"assert(tostring(msg):find('cannot yield across') ~= nil, 'clean message expected: '..tostring(msg))\n");
	}

	public void testYieldInsideStringGsubDiesCleanly() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local s = string.gsub('hello', 'l', function() fiber.yield('gsub') return 'x' end)\n" +
			"    return s\n" +
			"end)\n" +
			"local ok, msg = fiber.resume(f)\n" +
			"assert(ok == false, 'yield in gsub must fail')\n" +
			"assert(tostring(msg):find('cannot yield across') ~= nil, 'clean message expected: '..tostring(msg))\n");
	}

	// ------------------------------------------------------------------
	// regression: generic for and nested fibers
	// ------------------------------------------------------------------

	public void testGenericForWithYieldInBody() {
		runScript(
			"local function gen()\n" +
			"    local n = 0\n" +
			"    return function() n = n + 1; if n <= 3 then return n, n * 10 end end, nil, nil\n" +
			"end\n" +
			"local f = fiber.create(function()\n" +
			"    local sum = 0\n" +
			"    for k, v in gen() do\n" +
			"        sum = sum + k + v\n" +
			"        fiber.yield()\n" +
			"    end\n" +
			"    return sum\n" +
			"end)\n" +
			"fiber.resume(f)\n" +
			"fiber.resume(f)\n" +
			"fiber.resume(f)\n" +
			"local ok, sum = fiber.resume(f)\n" +
			"assert(ok and sum == 66, 'generic for with yield broken: '..tostring(sum))\n");
	}

	public void testNestedFibers() {
		runScript(
			"local inner = fiber.create(function() fiber.yield('inner') return 'inner-done' end)\n" +
			"local outer = fiber.create(function()\n" +
			"    local a = fiber.yield('outer1')\n" +
			"    local ok, b = fiber.resume(inner)\n" +
			"    local ok2, c = fiber.resume(inner)\n" +
			"    return a, b, c\n" +
			"end)\n" +
			"local r1, v1 = fiber.resume(outer)\n" +
			"assert(r1 and v1 == 'outer1')\n" +
			"local r2, x, y, z = fiber.resume(outer, 'resumed')\n" +
			"assert(r2 and x == 'resumed' and y == 'inner' and z == 'inner-done', 'nested fiber broken')\n");
	}

	// ------------------------------------------------------------------
	// regression: TFORCALL pushes a fiber frame, so yield inside the
	// iterator's own closure can suspend (matches coroutine parity)
	// ------------------------------------------------------------------

	public void testYieldInsideIterator() {
		runScript(
			"local function iter(s, c)\n" +
			"    fiber.yield('iter-called')\n" +
			"    if c >= 3 then return nil end\n" +
			"    return c + 1, 'v' .. (c + 1)\n" +
			"end\n" +
			"local f = fiber.create(function()\n" +
			"    local r = {}\n" +
			"    for i, v in iter, 0, 0 do\n" +
			"        r[#r + 1] = i .. ':' .. v\n" +
			"        fiber.yield('body')\n" +
			"    end\n" +
			"    return table.concat(r, ',')\n" +
			"end)\n" +
			"local r1, y1 = fiber.resume(f) assert(r1 and y1 == 'iter-called')\n" +
			"local r2, y2 = fiber.resume(f) assert(r2 and y2 == 'body')\n" +
			"local r3, y3 = fiber.resume(f) assert(r3 and y3 == 'iter-called')\n" +
			"local r4, y4 = fiber.resume(f) assert(r4 and y4 == 'body')\n" +
			"local r5, y5 = fiber.resume(f) assert(r5 and y5 == 'iter-called')\n" +
			"local r6, y6 = fiber.resume(f) assert(r6 and y6 == 'body')\n" +
			"local r7, y7 = fiber.resume(f) assert(r7 and y7 == 'iter-called')\n" +
			"local r8, final = fiber.resume(f)\n" +
			"assert(r8 and final == '1:v1,2:v2,3:v3', 'iterator yield broken: '..tostring(final))\n" +
			"assert(fiber.status(f) == 'dead')\n");
	}

	public void testMultiResultIteratorWithYields() {
		runScript(
			"local function iter(s, c)\n" +
			"    c = c + 1\n" +
			"    if c > 2 then return nil end\n" +
			"    fiber.yield('iter:'..c)\n" +
			"    return c, c * 100, c * 1000\n" +
			"end\n" +
			"local f = fiber.create(function()\n" +
			"    local acc = {}\n" +
			"    for i, a, b in iter, 0, 0 do\n" +
			"        fiber.yield('body:'..i)\n" +
			"        acc[#acc+1] = a + b\n" +
			"    end\n" +
			"    return table.concat(acc, ',')\n" +
			"end)\n" +
			"local r, y = fiber.resume(f) assert(r and y == 'iter:1')\n" +
			"local r2, y2 = fiber.resume(f) assert(r2 and y2 == 'body:1')\n" +
			"local r3, y3 = fiber.resume(f) assert(r3 and y3 == 'iter:2')\n" +
			"local r4, y4 = fiber.resume(f) assert(r4 and y4 == 'body:2')\n" +
			"local r5, final = fiber.resume(f)\n" +
			"assert(r5 and final == '1100,2200', 'multi-result iterator broken: '..tostring(final))\n");
	}

	public void testYieldInBodyWithBuiltinIterators() {
		runScript(
			"local f = fiber.create(function()\n" +
			"    local acc = {}\n" +
			"    for i, v in ipairs({'a','b','c'}) do\n" +
			"        fiber.yield(v)\n" +
			"        acc[#acc+1] = v\n" +
			"    end\n" +
			"    return table.concat(acc)\n" +
			"end)\n" +
			"local _, v1 = fiber.resume(f) assert(v1 == 'a')\n" +
			"local _, v2 = fiber.resume(f) assert(v2 == 'b')\n" +
			"local _, v3 = fiber.resume(f) assert(v3 == 'c')\n" +
			"local ok, final = fiber.resume(f)\n" +
			"assert(ok and final == 'abc')\n");
	}
}
