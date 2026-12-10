package rtg.util;

import gnu.trove.map.hash.TLongObjectHashMap;

/**
 * Timed map keyed by a packed chunk coordinate. Avoids allocating a location object on every lookup.
 */
public final class LongTimedCache<V> {

    private final int holdMillis;
    private final TLongObjectHashMap<V> map = new TLongObjectHashMap<V>();
    private long[] keys;
    private long[] times;
    private int head;
    private int tail;
    private int count;

    public LongTimedCache(int holdMillis) {
        this.holdMillis = holdMillis;
        this.keys = new long[256];
        this.times = new long[256];
    }

    public static long pack(int x, int z) {
        return ((long) x & 0xFFFFFFFFL) | (((long) z & 0xFFFFFFFFL) << 32);
    }

    public V get(long key) {
        expire();
        return map.get(key);
    }

    public void put(long key, V value) {
        expire();
        if (map.containsKey(key)) {
            map.put(key, value);
            return;
        }
        if (count == keys.length) {
            grow();
        }
        keys[tail] = key;
        times[tail] = System.currentTimeMillis();
        tail++;
        if (tail == keys.length) tail = 0;
        count++;
        map.put(key, value);
    }

    private void expire() {
        long now = System.currentTimeMillis();
        while (count > 0 && times[head] + holdMillis < now) {
            map.remove(keys[head]);
            head++;
            if (head == keys.length) head = 0;
            count--;
        }
    }

    private void grow() {
        int capacity = keys.length << 1;
        long[] newKeys = new long[capacity];
        long[] newTimes = new long[capacity];
        for (int i = 0; i < count; i++) {
            int source = head + i;
            if (source >= keys.length) source -= keys.length;
            newKeys[i] = keys[source];
            newTimes[i] = times[source];
        }
        keys = newKeys;
        times = newTimes;
        head = 0;
        tail = count;
    }
}
