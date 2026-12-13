package org.luaj.vm2.io;

/**
 * Typed tree node for the RPDB binary container (bd 12rw): the shared
 * save-data tree used by the engine Bundle facade and LuaTableIO's binary
 * envelope. Plain mutable fields - the codec is the only reader/writer of
 * the wire, everything else touches nodes through get/put by key.
 */
public final class BinNode {

	public static final byte T_OBJECT = 0;
	public static final byte T_ARRAY = 1;
	public static final byte T_STRING = 2;
	public static final byte T_INT = 3;
	public static final byte T_LONG = 4;
	public static final byte T_DOUBLE = 5;
	public static final byte T_TRUE = 6;
	public static final byte T_FALSE = 7;
	public static final byte T_NULL = 8;
	public static final byte T_INT_ARRAY = 9;
	public static final byte T_BOOL_ARRAY = 10;
	public static final byte T_STRING_ARRAY = 11;

	public byte tag = T_NULL;

	// OBJECT
	public String[] keys = null;
	public BinNode[] values = null;
	public int count = 0;

	// ARRAY
	public BinNode[] items = null;
	public int itemCount = 0;

	// scalars
	public String str = null;
	public long i = 0;
	public double d = 0;

	// typed arrays
	public int[] ia = null;
	public boolean[] ba = null;
	public String[] sa = null;

	public static BinNode object(int keyCapacity) {
		BinNode n = new BinNode();
		n.tag = T_OBJECT;
		n.keys = new String[Math.max(4, keyCapacity)];
		n.values = new BinNode[n.keys.length];
		return n;
	}

	public static BinNode array(int capacity) {
		BinNode n = new BinNode();
		n.tag = T_ARRAY;
		n.items = new BinNode[Math.max(2, capacity)];
		return n;
	}

	public static BinNode of(int v) {
		BinNode n = new BinNode();
		n.tag = T_INT;
		n.i = v;
		return n;
	}

	public static BinNode of(long v) {
		BinNode n = new BinNode();
		n.tag = T_LONG;
		n.i = v;
		return n;
	}

	public static BinNode of(double v) {
		BinNode n = new BinNode();
		n.tag = T_DOUBLE;
		n.d = v;
		return n;
	}

	public static BinNode of(boolean v) {
		BinNode n = new BinNode();
		n.tag = v ? T_TRUE : T_FALSE;
		return n;
	}

	public static BinNode of(String v) {
		BinNode n = new BinNode();
		n.tag = T_STRING;
		n.str = v;
		return n;
	}

	public static BinNode nullNode() {
		return new BinNode();
	}

	public boolean isNull() {
		return tag == T_NULL;
	}

	/** Put by key into an OBJECT node; overwrites an existing key. */
	public void put(String key, BinNode value) {
		for (int i = 0; i < count; i++) {
			if (keys[i].equals(key)) {
				values[i] = value;
				return;
			}
		}
		if (count == keys.length) {
			int cap = keys.length * 2;
			String[] nk = new String[cap];
			BinNode[] nv = new BinNode[cap];
			System.arraycopy(keys, 0, nk, 0, count);
			System.arraycopy(values, 0, nv, 0, count);
			keys = nk;
			values = nv;
		}
		keys[count] = key;
		values[count] = value;
		count++;
	}

	/** Get by key from an OBJECT node; null when the key is absent. */
	public BinNode get(String key) {
		for (int i = 0; i < count; i++) {
			if (keys[i].equals(key)) {
				return values[i];
			}
		}
		return null;
	}

	/** Remove a key from an OBJECT node (org.json put(key,null) semantics). */
	public void remove(String key) {
		for (int i = 0; i < count; i++) {
			if (keys[i].equals(key)) {
				int tail = count - i - 1;
				if (tail > 0) {
					System.arraycopy(keys, i + 1, keys, i, tail);
					System.arraycopy(values, i + 1, values, i, tail);
				}
				keys[--count] = null;
				values[count] = null;
				return;
			}
		}
	}

	public void add(BinNode item) {
		if (itemCount == items.length) {
			int cap = items.length * 2;
			BinNode[] ni = new BinNode[cap];
			System.arraycopy(items, 0, ni, 0, itemCount);
			items = ni;
		}
		items[itemCount++] = item;
	}
}
