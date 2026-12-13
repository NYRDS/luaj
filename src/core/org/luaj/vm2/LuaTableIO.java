/*******************************************************************************
 * Copyright (c) 2026 NYRDS.
 * Remixed Pixel Dungeon fork addition: fast save-data table serialization.
 *
 * Recursive LuaTable <-> compact JSON text converter used by the game's
 * script save-data contract (storage.lua SCRIPTS_DATA, item/levelObject/buff
 * scriptData). Lives inside the fork so it can walk LuaTable's internal
 * array/hash storage directly - no per-node wrapper churn, unlike the
 * interpreted pure-lua serializers (serpent, rxi/json.lua).
 *
 * Wire format: {"~rpd_save_v1":1,"d":<payload>}
 * - contiguous 1..n sequences -> JSON arrays
 * - anything else -> JSON object; integer keys as "#<n>"; empty table -> {}
 * - nil values are dropped (lua tables cannot hold them anyway)
 * - lua strings are byte strings: bytes 0x7F..0xFF ride as raw chars, so a
 *   round trip is byte-exact
 * - inf/-inf/nan ride as the marker strings "#~inf"/"#~-inf"/"#~nan"
 *   (encoding a real string equal to a marker throws instead of corrupting)
 * - functions, userdata and non-string/int keys throw, like serpent
 * - decode() returns null when the marker is absent so callers can fall back
 *   to legacy serpent text (old saves stay loadable forever)
 ******************************************************************************/
package org.luaj.vm2;

public final class LuaTableIO {

	static final String MARKER = "~rpd_save_v1";
	static final String ENVELOPE_HEAD = "{\"" + MARKER + "\":1,\"d\":";
	private static final String S_INF = "#~inf";
	private static final String S_NINF = "#~-inf";
	private static final String S_NAN = "#~nan";
	private static final int MAX_DEPTH = 256;

	private LuaTableIO() {
	}

	/** Serialize a lua table to the save-data envelope text. */
	public static String encode(LuaValue value) {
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

	/**
	 * Restore a lua table from save-data text.
	 *
	 * @return the restored table, or null when the text is not
	 * save-data-envelope format (legacy serpent strings load via the caller's
	 * fallback path).
	 */
	public static LuaTable decode(String s) {
		if (s == null || !s.startsWith(ENVELOPE_HEAD)) {
			return null;
		}
		ParseState ps = new ParseState(s);
		ps.i = ENVELOPE_HEAD.length();
		LuaValue parsed = parseValue(ps, 0);
		return parsed instanceof LuaTable ? (LuaTable) parsed : null;
	}

	// ------------------------------------------------------------------ encode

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
			encodeKey(sb, i + 1);
			encodeEntryValue(table.array[i], sb, depth);
		}
		for (int b = 0; b < table.hash.length; b++) {
			for (LuaTable.Slot s = table.hash[b]; s != null; s = s.rest()) {
				LuaTable.StrongSlot e = s.first();
				if (e == null) {
					continue;
				}
				LuaValue v = e.value();
				if (!isPresent(v)) {
					continue;
				}
				if (!first) {
					sb.append(',');
				}
				first = false;
				encodeKey(sb, e.key());
				encodeEntryValue(v, sb, depth);
			}
		}
		sb.append('}');
	}

	private static boolean isPresent(LuaValue v) {
		return v != null && !v.isnil();
	}

	private static void encodeKey(StringBuilder sb, LuaValue key) {
		if (key instanceof LuaInteger) {
			sb.append('"').append('#').append(key.toint()).append("\":");
		} else if (key instanceof LuaString) {
			String s = key.tojstring();
			if (s.startsWith("#")) {
				throw new LuaError("LuaTableIO: string keys starting with '#' are not supported: " + s);
			}
			encodeString(s, ((LuaString) key), sb);
			sb.append(':');
		}
	}

	private static void encodeKey(StringBuilder sb, int key) {
		sb.append('"').append('#').append(key).append("\":");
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
			sb.append('"').append(S_NAN).append('"');
		} else if (d == Double.POSITIVE_INFINITY) {
			sb.append('"').append(S_INF).append('"');
		} else if (d == Double.NEGATIVE_INFINITY) {
			sb.append('"').append(S_NINF).append('"');
		} else {
			// Double.toString round-trips exactly per the java spec
			sb.append(Double.toString(d));
		}
	}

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

	// ------------------------------------------------------------------ decode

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
