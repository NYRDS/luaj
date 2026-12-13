package org.luaj.vm2.io;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;

/**
 * RPDB binary container codec (bd 12rw): tagged tree <-> bytes with varint
 * scalars and a per-file key dictionary (entity bundles repeat the same key
 * names for every entity, so dictionary ids pay for themselves immediately).
 *
 * Wire: "RPDB" magic | version u8 | node
 * node: tag u8, then per tag:
 *   OBJECT: varint count, per entry varint keyId (keyId == dictSize means a
 *           new inline key follows) + node
 *   ARRAY:  varint count + nodes
 *   STRING: varint len + UTF-8 bytes
 *   INT/LONG: zigzag varint; DOUBLE: 8 bytes LE; TRUE/FALSE/NULL: bare tag
 *   INT_ARRAY: varint count + zigzag varints
 *   BOOL_ARRAY: varint count + 0/1 bytes
 *   STRING_ARRAY: varint count + strings
 */
public final class RpdBin {

	public static final byte[] MAGIC = {'R', 'P', 'D', 'B'};
	public static final byte VERSION = 1;

	private RpdBin() {
	}

	// ------------------------------------------------------------------ write

	public static byte[] encode(BinNode root) {
		ByteArrayOutputStream out = new ByteArrayOutputStream(512);
		out.write(MAGIC, 0, MAGIC.length);
		out.write(VERSION);
		writeNode(out, root, new ArrayList<>());
		return out.toByteArray();
	}

	private static void writeNode(ByteArrayOutputStream out, BinNode n, ArrayList<String> dict) {
		switch (n.tag) {
			case BinNode.T_OBJECT:
				out.write(BinNode.T_OBJECT);
				writeVarint(out, n.count);
				for (int i = 0; i < n.count; i++) {
					writeKey(out, n.keys[i], dict);
					writeNode(out, n.values[i], dict);
				}
				break;
			case BinNode.T_ARRAY:
				out.write(BinNode.T_ARRAY);
				writeVarint(out, n.itemCount);
				for (int i = 0; i < n.itemCount; i++) {
					writeNode(out, n.items[i], dict);
				}
				break;
			case BinNode.T_STRING:
				out.write(BinNode.T_STRING);
				byte[] bytes = n.str.getBytes(StandardCharsets.UTF_8);
				writeVarint(out, bytes.length);
				out.write(bytes, 0, bytes.length);
				break;
			case BinNode.T_INT:
				out.write(BinNode.T_INT);
				writeZigzag(out, (long) (int) n.i);
				break;
			case BinNode.T_LONG:
				out.write(BinNode.T_LONG);
				writeZigzag(out, n.i);
				break;
			case BinNode.T_DOUBLE:
				out.write(BinNode.T_DOUBLE);
				long bits = Double.doubleToLongBits(n.d);
				for (int s = 0; s < 64; s += 8) {
					out.write((int) ((bits >>> s) & 0xFF));
				}
				break;
			case BinNode.T_TRUE:
			case BinNode.T_FALSE:
			case BinNode.T_NULL:
				out.write(n.tag);
				break;
			case BinNode.T_INT_ARRAY:
				out.write(BinNode.T_INT_ARRAY);
				writeVarint(out, n.ia.length);
				for (int v : n.ia) {
					writeZigzag(out, v);
				}
				break;
			case BinNode.T_BOOL_ARRAY:
				out.write(BinNode.T_BOOL_ARRAY);
				writeVarint(out, n.ba.length);
				for (boolean v : n.ba) {
					out.write(v ? 1 : 0);
				}
				break;
			case BinNode.T_STRING_ARRAY:
				out.write(BinNode.T_STRING_ARRAY);
				writeVarint(out, n.sa.length);
				for (String s : n.sa) {
					byte[] b = s.getBytes(StandardCharsets.UTF_8);
					writeVarint(out, b.length);
					out.write(b, 0, b.length);
				}
				break;
			default:
				throw new IllegalArgumentException("RPDB: bad node tag " + n.tag);
		}
	}

	private static void writeKey(ByteArrayOutputStream out, String key, ArrayList<String> dict) {
		int id = dict.indexOf(key);
		if (id < 0) {
			writeVarint(out, dict.size()); // signals "new key inline"
			dict.add(key);
			byte[] b = key.getBytes(StandardCharsets.UTF_8);
			writeVarint(out, b.length);
			out.write(b, 0, b.length);
		} else {
			writeVarint(out, id);
		}
	}

	private static void writeVarint(ByteArrayOutputStream out, long v) {
		// unsigned base-128; callers pass non-negative lengths/ids/counts
		while ((v & ~0x7F) != 0) {
			out.write((int) ((v & 0x7F) | 0x80));
			v >>>= 7;
		}
		out.write((int) v);
	}

	private static void writeZigzag(ByteArrayOutputStream out, long v) {
		writeVarint(out, (v << 1) ^ (v >> 63));
	}

	// ------------------------------------------------------------------ read

	/** Decode a container; null when the bytes are not an RPDB container. */
	public static BinNode decode(byte[] bytes) {
		if (bytes == null || bytes.length < MAGIC.length + 2) {
			return null;
		}
		for (int i = 0; i < MAGIC.length; i++) {
			if (bytes[i] != MAGIC[i]) {
				return null;
			}
		}
		if (bytes[MAGIC.length] != VERSION) {
			return null;
		}
		Cursor c = new Cursor(bytes, MAGIC.length + 1);
		try {
			return readNode(c, new ArrayList<>());
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static final class Cursor {
		final byte[] b;
		int pos;

		Cursor(byte[] b, int pos) {
			this.b = b;
			this.pos = pos;
		}

		int u8() {
			if (pos >= b.length) {
				throw new IllegalStateException("RPDB: truncated");
			}
			return b[pos++] & 0xFF;
		}

		long varint() {
			long v = 0;
			int shift = 0;
			while (true) {
				int x = u8();
				v |= (long) (x & 0x7F) << shift;
				if ((x & 0x80) == 0) {
					return v;
				}
				shift += 7;
				if (shift > 63) {
					throw new IllegalStateException("RPDB: varint overflow");
				}
			}
		}

		long zigzag() {
			long v = varint();
			return (v >>> 1) ^ -(v & 1);
		}

		String utf8(int len) {
			if (len < 0 || pos + len > b.length) {
				throw new IllegalStateException("RPDB: truncated string");
			}
			String s = new String(b, pos, len, StandardCharsets.UTF_8);
			pos += len;
			return s;
		}
	}

	private static BinNode readNode(Cursor c, ArrayList<String> dict) {
		int tag = c.u8();
		switch (tag) {
			case BinNode.T_OBJECT: {
				int count = (int) c.varint();
				BinNode n = BinNode.object(count);
				n.count = count;
				for (int i = 0; i < count; i++) {
					long id = c.varint();
					if (id == dict.size()) {
						int len = (int) c.varint();
						dict.add(c.utf8(len));
					} else if (id > dict.size()) {
						throw new IllegalStateException("RPDB: bad key id");
					}
					n.keys[i] = dict.get((int) id);
					n.values[i] = readNode(c, dict);
				}
				return n;
			}
			case BinNode.T_ARRAY: {
				int count = (int) c.varint();
				BinNode n = BinNode.array(count);
				n.itemCount = count;
				for (int i = 0; i < count; i++) {
					n.items[i] = readNode(c, dict);
				}
				return n;
			}
			case BinNode.T_STRING: {
				int len = (int) c.varint();
				BinNode n = new BinNode();
				n.tag = BinNode.T_STRING;
				n.str = c.utf8(len);
				return n;
			}
			case BinNode.T_INT: {
				BinNode n = new BinNode();
				n.tag = BinNode.T_INT;
				n.i = c.zigzag();
				return n;
			}
			case BinNode.T_LONG: {
				BinNode n = new BinNode();
				n.tag = BinNode.T_LONG;
				n.i = c.zigzag();
				return n;
			}
			case BinNode.T_DOUBLE: {
				BinNode n = new BinNode();
				n.tag = BinNode.T_DOUBLE;
				long bits = 0;
				for (int s = 0; s < 64; s += 8) {
					bits |= (long) c.u8() << s;
				}
				n.d = Double.longBitsToDouble(bits);
				return n;
			}
			case BinNode.T_TRUE:
			case BinNode.T_FALSE:
			case BinNode.T_NULL: {
				BinNode n = new BinNode();
				n.tag = (byte) tag;
				return n;
			}
			case BinNode.T_INT_ARRAY: {
				int count = (int) c.varint();
				BinNode n = new BinNode();
				n.tag = BinNode.T_INT_ARRAY;
				n.ia = new int[count];
				for (int i = 0; i < count; i++) {
					n.ia[i] = (int) c.zigzag();
				}
				return n;
			}
			case BinNode.T_BOOL_ARRAY: {
				int count = (int) c.varint();
				BinNode n = new BinNode();
				n.tag = BinNode.T_BOOL_ARRAY;
				n.ba = new boolean[count];
				for (int i = 0; i < count; i++) {
					n.ba[i] = c.u8() != 0;
				}
				return n;
			}
			case BinNode.T_STRING_ARRAY: {
				int count = (int) c.varint();
				BinNode n = new BinNode();
				n.tag = BinNode.T_STRING_ARRAY;
				n.sa = new String[count];
				for (int i = 0; i < count; i++) {
					n.sa[i] = c.utf8((int) c.varint());
				}
				return n;
			}
			default:
				throw new IllegalStateException("RPDB: bad node tag " + tag);
		}
	}

}
