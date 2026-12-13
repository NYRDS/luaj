/*******************************************************************************
 * Copyright (c) 2026 NYRDS.
 * Remixed Pixel Dungeon fork addition: fast save-data table serialization.
 *
 * Recursive LuaTable <-> save-data wire converter used by the game's script
 * save contract (storage.lua SCRIPTS_DATA, item/levelObject/mob/object/plant/
 * buff/weapon scriptData strings). Lives inside the fork so it can walk
 * LuaTable's internal array/hash storage directly - no per-node wrapper
 * churn, unlike the interpreted pure-lua serializers (serpent, rxi/json.lua).
 *
 * Wire history (readers are cumulative, writers move forward):
 * - serpent: the pre-2026-12 lua serializer; loads via the engine's lua-side
 *   fallback (scripts/lib/commonClasses.lua saveDecode) - beta.8-era saves
 *   keep loading forever.
 * - JSON v1 (envelope {"~rpd_save_v1":1,"d":...}): shipped briefly on master
 *   only; still parsed here so those dev saves load.
 * - binary v2 (current): 0x01 prefix char + RPDB container bytes mapped to
 *   chars - the byte values can never collide with '{'-rooted JSON or the
 *   serpent text forms.
 *
 * Node conventions (shared with the JSON v1 text form):
 * - contiguous 1..n sequences -> ARRAY; anything else -> OBJECT; integer
 *   keys as "#<n>"; empty table -> OBJECT; nil values dropped
 * - lua strings ride their raw bytes (latin-1 mapped into the java String,
 *   byte-exact round trip); functions, userdata, cycles, nesting past the
 *   cap and string keys starting with '#' throw
 * - inf/nan are native DOUBLE nodes here (the JSON v1 marker strings are
 *   only meaningful to the v1 reader)
 ******************************************************************************/
package org.luaj.vm2;

import org.luaj.vm2.io.BinNode;
import org.luaj.vm2.io.RpdBin;

public final class LuaTableIO {

	static final String MARKER = "~rpd_save_v1";
	static final String ENVELOPE_HEAD = "{\"" + MARKER + "\":1,\"d\":";
	private static final char BIN_PREFIX = '\u0001';
	private static final int MAX_DEPTH = 256;

	private LuaTableIO() {
	}

	/** Serialize a lua table to the save-data wire string (binary envelope). */
	public static String encode(LuaValue value) {
		if (!(value instanceof LuaTable)) {
			throw new LuaError("LuaTableIO.encode: table expected, got " + value.typename());
		}
		StringBuilder sb = new StringBuilder(256);
		sb.append(BIN_PREFIX);
		byte[] raw = RpdBin.encode(buildNode((LuaTable) value, 0));
		for (int i = 0; i < raw.length; i++) {
			sb.append((char) (raw[i] & 0xFF));
		}
		return sb.toString();
	}

	/**
	 * Restore a lua table from save-data wire text.
	 *
	 * @return the restored table, or null when the text is neither the binary
	 * envelope nor the JSON v1 envelope (legacy serpent strings load via the
	 * caller's fallback path).
	 */
	public static LuaTable decode(String s) {
		if (s == null || s.isEmpty()) {
			return null;
		}
		if (s.charAt(0) == BIN_PREFIX) {
			byte[] raw = new byte[s.length() - 1];
			for (int i = 1; i < s.length(); i++) {
				char c = s.charAt(i);
				if (c > 0xFF) {
					return null; // not our latin-1 mapping
				}
				raw[i - 1] = (byte) c;
			}
			BinNode node = RpdBin.decode(raw);
			return node == null ? null : readBin(node, 0);
		}
		if (s.startsWith(ENVELOPE_HEAD)) {
			ParseState ps = new ParseState(s);
			ps.i = ENVELOPE_HEAD.length();
			LuaValue parsed = parseValue(ps, 0);
			return parsed instanceof LuaTable ? (LuaTable) parsed : null;
		}
		return null;
	}

	// ------------------------------------------------------------- lua -> node

	private static BinNode buildNode(LuaTable table, int depth) {
		if (depth > MAX_DEPTH) {
			throw new LuaError("LuaTableIO: nesting deeper than " + MAX_DEPTH);
		}

		// collect all present key/value pairs from both table parts
		int count = 0;
		int maxIntKey = 0;
		boolean allIntKeys = true;
		for (int i = 0; i < table.array.length; i++) {
			if (isPresent(table.array[i])) {
				count++;
				if (maxIntKey < i + 1) {
					maxIntKey = i + 1;
				}
			}
		}
		for (int b = 0; b < table.hash.length; b++) {
			for (LuaTable.Slot s = table.hash[b]; s != null; s = s.rest()) {
				LuaTable.StrongSlot first = s.first();
				if (first == null) {
					continue; // weak-table tombstone
				}
				count++;
				LuaValue key = first.key();
				if (key instanceof LuaInteger) {
					int k = key.toint();
					if (k > maxIntKey) {
						maxIntKey = k;
					}
				} else if (key instanceof LuaString) {
					allIntKeys = false;
				} else {
					throw new LuaError("LuaTableIO: unsupported key type " + key.typename());
				}
			}
		}

		boolean sequence = allIntKeys && count > 0 && count == maxIntKey;

		if (sequence) {
			BinNode n = BinNode.array(maxIntKey);
			for (int i = 1; i <= maxIntKey; i++) {
				n.add(valueNode(table.rawget(i), depth));
			}
			return n;
		}

		BinNode n = BinNode.object(count);
		for (int i = 0; i < table.array.length; i++) {
			if (!isPresent(table.array[i])) {
				continue;
			}
			n.put("#" + (i + 1), valueNode(table.array[i], depth));
		}
		for (int b = 0; b < table.hash.length; b++) {
			for (LuaTable.Slot s = table.hash[b]; s != null; s = s.rest()) {
				LuaTable.StrongSlot e = s.first();
				if (e == null || !isPresent(e.value())) {
					continue;
				}
				n.put(keyString(e.key()), valueNode(e.value(), depth));
			}
		}
		return n;
	}

	private static String keyString(LuaValue key) {
		if (key instanceof LuaInteger) {
			return "#" + key.toint();
		}
		String s = latin1((LuaString) key);
		if (s.startsWith("#")) {
			throw new LuaError("LuaTableIO: string keys starting with '#' are not supported: " + s);
		}
		return s;
	}

	private static boolean isPresent(LuaValue v) {
		return v != null && !v.isnil();
	}

	private static BinNode valueNode(LuaValue v, int depth) {
		switch (v.type()) {
			case LuaValue.TTABLE:
				return buildNode((LuaTable) v, depth + 1);
			case LuaValue.TNUMBER:
				if (v instanceof LuaInteger) {
					return BinNode.of(v.toint());
				}
				return BinNode.of(v.todouble());
			case LuaValue.TSTRING:
				return BinNode.of(latin1((LuaString) v));
			case LuaValue.TBOOLEAN:
				return BinNode.of(v.toboolean());
			default:
				throw new LuaError("LuaTableIO: unsupported value type " + v.typename());
		}
	}

	/** Raw bytes as chars - byte-exact through any java String handling. */
	private static String latin1(LuaString ls) {
		byte[] bytes = ls.m_bytes;
		StringBuilder sb = new StringBuilder(ls.m_length);
		int end = ls.m_offset + ls.m_length;
		for (int i = ls.m_offset; i < end; i++) {
			sb.append((char) (bytes[i] & 0xFF));
		}
		return sb.toString();
	}

	// ------------------------------------------------------------- node -> lua

	private static LuaTable readBin(BinNode n, int depth) {
		if (depth > MAX_DEPTH) {
			throw new LuaError("LuaTableIO: nesting deeper than " + MAX_DEPTH);
		}
		if (n.tag == BinNode.T_ARRAY) {
			LuaTable t = new LuaTable();
			for (int i = 0; i < n.itemCount; i++) {
				LuaValue v = binValue(n.items[i], depth);
				if (!v.isnil()) {
					t.rawset(i + 1, v);
				}
			}
			return t;
		}
		if (n.tag == BinNode.T_OBJECT) {
			LuaTable t = new LuaTable();
			for (int i = 0; i < n.count; i++) {
				String key = n.keys[i];
				LuaValue v = binValue(n.values[i], depth);
				if (v.isnil()) {
					continue;
				}
				if (key.startsWith("#")) {
					t.rawset(LuaInteger.valueOf(Integer.parseInt(key.substring(1))), v);
				} else {
					t.rawset(LuaString.valueOf(binBytes(key)), v);
				}
			}
			return t;
		}
		throw new LuaError("LuaTableIO: bad root node tag " + n.tag);
	}

	private static LuaValue binValue(BinNode n, int depth) {
		switch (n.tag) {
			case BinNode.T_OBJECT:
			case BinNode.T_ARRAY:
				return readBin(n, depth + 1);
			case BinNode.T_STRING:
				return LuaString.valueOf(binBytes(n.str));
			case BinNode.T_INT:
				return LuaInteger.valueOf((int) n.i);
			case BinNode.T_LONG:
				if (n.i >= Integer.MIN_VALUE && n.i <= Integer.MAX_VALUE) {
					return LuaInteger.valueOf((int) n.i);
				}
				return LuaValue.valueOf((double) n.i);
			case BinNode.T_DOUBLE:
				return LuaValue.valueOf(n.d);
			case BinNode.T_TRUE:
				return LuaValue.TRUE;
			case BinNode.T_FALSE:
				return LuaValue.FALSE;
			default:
				return LuaValue.NIL;
		}
	}

	/** Inverse of latin1(): chars back to the exact original bytes. */
	private static byte[] binBytes(String s) {
		boolean high = false;
		for (int i = 0; i < s.length(); i++) {
			if (s.charAt(i) > 0xFF) {
				high = true;
				break;
			}
		}
		if (high) {
			// never produced by our writer; ride real text as UTF-8
			return s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
		}
		byte[] bytes = new byte[s.length()];
		for (int i = 0; i < s.length(); i++) {
			bytes[i] = (byte) s.charAt(i);
		}
		return bytes;
	}

	// ------------------------------------------------- legacy JSON v1 reader

	/** Serialize a lua table to the legacy JSON v1 envelope text. */
	static String encodeJson(LuaValue value) {
		if (!(value instanceof LuaTable)) {
			throw new LuaError("LuaTableIO.encode: table expected, got " + value.typename());
		}
		StringBuilder sb = new StringBuilder(256);
		sb.append('{');
		sb.append('"').append(MARKER).append("\":1,");
		sb.append("\"d\":");
		encodeValue((LuaTable) value, sb, 0);
		sb.append('}');
		return sb.toString();
	}

	private static void encodeValue(LuaTable table, StringBuilder sb, int depth) {
		if (depth > MAX_DEPTH) {
			throw new LuaError("LuaTableIO: nesting deeper than " + MAX_DEPTH);
		}

		// collect all present key/value pairs from both table parts
		int count = 0;
		int maxIntKey = 0;
		boolean allIntKeys = true;
		for (int i = 0; i < table.array.length; i++) {
			if (isPresent(table.array[i])) {
				count++;
				if (maxIntKey < i + 1) {
					maxIntKey = i + 1;
				}
			}
		}
		for (int b = 0; b < table.hash.length; b++) {
			for (LuaTable.Slot s = table.hash[b]; s != null; s = s.rest()) {
				LuaTable.StrongSlot first = s.first();
				if (first == null) {
					continue; // weak-table tombstone
				}
				count++;
				LuaValue key = first.key();
				if (key instanceof LuaInteger) {
					int k = key.toint();
					if (k > maxIntKey) {
						maxIntKey = k;
					}
				} else if (key instanceof LuaString) {
					allIntKeys = false;
				} else {
					throw new LuaError("LuaTableIO: unsupported key type " + key.typename());
				}
			}
		}

		boolean sequence = allIntKeys && count > 0 && count == maxIntKey;

		sb.append(sequence ? '[' : '{');
		if (sequence) {
			for (int i = 1; i <= maxIntKey; i++) {
				if (i > 1) {
					sb.append(',');
				}
				encodeEntryValue(table.rawget(i), sb, depth);
			}
			sb.append(']');
			return;
		}

		boolean first = true;
		for (int i = 0; i < table.array.length; i++) {
			if (!isPresent(table.array[i])) {
				continue;
			}
			if (!first) {
				sb.append(',');
			}
			first = false;
			sb.append('"').append('#').append(i + 1).append("\":");
			encodeEntryValue(table.array[i], sb, depth);
		}
		for (int b = 0; b < table.hash.length; b++) {
			for (LuaTable.Slot s = table.hash[b]; s != null; s = s.rest()) {
				LuaTable.StrongSlot e = s.first();
				if (e == null || !isPresent(e.value())) {
					continue;
				}
				if (!first) {
					sb.append(',');
				}
				first = false;
				if (e.key() instanceof LuaInteger) {
					sb.append('"').append('#').append(e.key().toint()).append("\":");
				} else {
					String key = e.key().tojstring();
					if (key.startsWith("#")) {
						throw new LuaError("LuaTableIO: string keys starting with '#' are not supported: " + key);
					}
					encodeString(key, (LuaString) e.key(), sb);
					sb.append(':');
				}
				encodeEntryValue(e.value(), sb, depth);
			}
		}
		sb.append('}');
	}

	private static void encodeEntryValue(LuaValue v, StringBuilder sb, int depth) {
		switch (v.type()) {
			case LuaValue.TTABLE:
				encodeValue((LuaTable) v, sb, depth + 1);
				break;
			case LuaValue.TNUMBER:
				encodeNumber(v, sb);
				break;
			case LuaValue.TSTRING:
				encodeString(v.tojstring(), (LuaString) v, sb);
				break;
			case LuaValue.TBOOLEAN:
				sb.append(v.toboolean() ? "true" : "false");
				break;
			default:
				throw new LuaError("LuaTableIO: unsupported value type " + v.typename());
		}
	}

	private static void encodeNumber(LuaValue v, StringBuilder sb) {
		if (v instanceof LuaInteger) {
			sb.append(v.toint());
			return;
		}
		double d = v.todouble();
		if (Double.isNaN(d)) {
			sb.append("\"#~nan\"");
		} else if (d == Double.POSITIVE_INFINITY) {
			sb.append("\"#~inf\"");
		} else if (d == Double.NEGATIVE_INFINITY) {
			sb.append("\"#~-inf\"");
		} else {
			sb.append(Double.toString(d));
		}
	}

	private static final String S_INF = "#~inf";
	private static final String S_NINF = "#~-inf";
	private static final String S_NAN = "#~nan";

	private static void encodeString(String s, LuaString ls, StringBuilder sb) {
		if (S_INF.equals(s) || S_NINF.equals(s) || S_NAN.equals(s) || MARKER.equals(s)) {
			throw new LuaError("LuaTableIO: reserved save-data string value: " + s);
		}
		sb.append('"');
		byte[] bytes = ls.m_bytes;
		int off = ls.m_offset;
		int end = off + ls.m_length;
		for (int i = off; i < end; i++) {
			int c = bytes[i] & 0xFF;
			switch (c) {
				case '"':
					sb.append('\\').append('"');
					break;
				case '\\':
					sb.append('\\').append('\\');
					break;
				case '\n':
					sb.append('\\').append('n');
					break;
				case '\r':
					sb.append('\\').append('r');
					break;
				case '\t':
					sb.append('\\').append('t');
					break;
				case '\b':
					sb.append('\\').append('b');
					break;
				case '\f':
					sb.append('\\').append('f');
					break;
				default:
					if (c < 0x20) {
						sb.append('\\').append('u');
						String hex = Integer.toHexString(c);
						for (int pad = hex.length(); pad < 4; pad++) {
							sb.append('0');
						}
						sb.append(hex);
					} else {
						// bytes 0x7F..0xFF ride as chars 0x7F..0xFF - byte-exact
						sb.append((char) c);
					}
			}
		}
		sb.append('"');
	}

	private static final class ParseState {
		final String s;
		int i;

		ParseState(String s) {
			this.s = s;
		}

		boolean eof() {
			return i >= s.length();
		}

		char peek() {
			return s.charAt(i);
		}

		boolean expect(char c) {
			if (!eof() && s.charAt(i) == c) {
				i++;
				return true;
			}
			return false;
		}

		boolean matchColon() {
			return expect(':');
		}

		boolean skipComma() {
			return expect(',');
		}

		boolean matchQuote() {
			return expect('"');
		}
	}

	private static LuaValue parseValue(ParseState ps, int depth) {
		if (depth > MAX_DEPTH) {
			throw new LuaError("LuaTableIO: nesting deeper than " + MAX_DEPTH);
		}
		if (ps.eof()) {
			throw new LuaError("LuaTableIO: truncated save data");
		}
		char c = ps.peek();
		switch (c) {
			case '{':
				return parseObject(ps, depth);
			case '[':
				return parseArray(ps, depth);
			case '"':
				return parseString(ps);
			default:
				return parseLiteral(ps);
		}
	}

	private static LuaValue parseObject(ParseState ps, int depth) {
		ps.expect('{');
		LuaTable t = new LuaTable();
		if (ps.expect('}')) {
			return t;
		}
		while (!ps.eof()) {
			if (!ps.matchQuote()) {
				throw new LuaError("LuaTableIO: expected key string at " + ps.i);
			}
			String key = decodeStringBody(ps);
			if (!ps.matchColon()) {
				throw new LuaError("LuaTableIO: expected ':' at " + ps.i);
			}
			LuaValue v = parseValue(ps, depth + 1);
			if (key.startsWith("#")) {
				t.rawset(LuaInteger.valueOf(Integer.parseInt(key.substring(1))), v);
			} else {
				t.rawset(LuaString.valueOf(key), v);
			}
			if (ps.expect('}')) {
				return t;
			}
			if (!ps.skipComma()) {
				throw new LuaError("LuaTableIO: expected ',' or '}' at " + ps.i);
			}
		}
		throw new LuaError("LuaTableIO: truncated object");
	}

	private static LuaValue parseArray(ParseState ps, int depth) {
		ps.expect('[');
		LuaTable t = new LuaTable();
		int index = 1;
		if (ps.expect(']')) {
			return t;
		}
		while (!ps.eof()) {
			LuaValue v = parseValue(ps, depth + 1);
			if (!v.isnil()) {
				t.rawset(index, v);
			}
			index++;
			if (ps.expect(']')) {
				return t;
			}
			if (!ps.skipComma()) {
				throw new LuaError("LuaTableIO: expected ',' or ']' at " + ps.i);
			}
		}
		throw new LuaError("LuaTableIO: truncated array");
	}

	private static LuaValue parseString(ParseState ps) {
		ps.matchQuote();
		String s = decodeStringBody(ps);
		if (S_INF.equals(s)) {
			return LuaValue.valueOf(Double.POSITIVE_INFINITY);
		}
		if (S_NINF.equals(s)) {
			return LuaValue.valueOf(Double.NEGATIVE_INFINITY);
		}
		if (S_NAN.equals(s)) {
			return LuaValue.valueOf(Double.NaN);
		}
		// rebuild the byte string: chars <= 0xFF are literal bytes (what the
		// encoder wrote); anything higher is real text, ride it as UTF-8
		boolean high = false;
		for (int i = 0; i < s.length(); i++) {
			if (s.charAt(i) > 0xFF) {
				high = true;
				break;
			}
		}
		if (!high) {
			byte[] bytes = new byte[s.length()];
			for (int i = 0; i < s.length(); i++) {
				bytes[i] = (byte) s.charAt(i);
			}
			return LuaString.valueOf(bytes);
		}
		return LuaString.valueOf(s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/** Parse a quoted-string body (opening quote already consumed). */
	private static String decodeStringBody(ParseState ps) {
		StringBuilder sb = new StringBuilder();
		while (!ps.eof()) {
			char c = ps.s.charAt(ps.i++);
			if (c == '"') {
				return sb.toString();
			}
			if (c != '\\') {
				sb.append(c);
				continue;
			}
			if (ps.eof()) {
				break;
			}
			char e = ps.s.charAt(ps.i++);
			switch (e) {
				case '"':
					sb.append('"');
					break;
				case '\\':
					sb.append('\\');
					break;
				case 'n':
					sb.append('\n');
					break;
				case 'r':
					sb.append('\r');
					break;
				case 't':
					sb.append('\t');
					break;
				case 'b':
					sb.append('\b');
					break;
				case 'f':
					sb.append('\f');
					break;
				case 'u':
					int hex = Integer.parseInt(ps.s.substring(ps.i, ps.i + 4), 16);
					ps.i += 4;
					sb.append((char) hex);
					break;
				default:
					throw new LuaError("LuaTableIO: bad escape '\\" + e + "'");
			}
		}
		throw new LuaError("LuaTableIO: truncated string");
	}

	private static LuaValue parseLiteral(ParseState ps) {
		int start = ps.i;
		while (!ps.eof()) {
			char c = ps.peek();
			if (c == ',' || c == '}' || c == ']') {
				break;
			}
			ps.i++;
		}
		String lit = ps.s.substring(start, ps.i).trim();
		if ("true".equals(lit)) {
			return LuaValue.TRUE;
		}
		if ("false".equals(lit)) {
			return LuaValue.FALSE;
		}
		if ("null".equals(lit)) {
			return LuaValue.NIL;
		}
		if (lit.indexOf('.') < 0 && lit.indexOf('e') < 0 && lit.indexOf('E') < 0) {
			try {
				return LuaInteger.valueOf(Integer.parseInt(lit));
			} catch (NumberFormatException ignored) {
				// fall through to double
			}
		}
		return LuaValue.valueOf(Double.parseDouble(lit));
	}
}
