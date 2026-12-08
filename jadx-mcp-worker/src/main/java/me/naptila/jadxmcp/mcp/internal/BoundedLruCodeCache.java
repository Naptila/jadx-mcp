package me.naptila.jadxmcp.mcp.internal;

import jadx.api.ICodeCache;
import jadx.api.ICodeInfo;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe LRU {@link ICodeCache} bounded by both class count and total character footprint
 * so broad code inspections cannot accumulate unbounded decompiled AST/strings on the heap.
 */
public final class BoundedLruCodeCache implements ICodeCache {
    private static final int DEFAULT_MAX_ENTRIES = 128;
    private static final long DEFAULT_MAX_CHARS = 24L * 1024L * 1024L;

    private final int maxEntries;
    private final long maxChars;
    private final LinkedHashMap<String, ICodeInfo> map;
    private long currentChars;

    public BoundedLruCodeCache() {
        this(DEFAULT_MAX_ENTRIES, DEFAULT_MAX_CHARS);
    }

    public BoundedLruCodeCache(int maxEntries, long maxChars) {
        if (maxEntries < 1 || maxChars < 1024) {
            throw new IllegalArgumentException("Invalid cache bounds");
        }
        this.maxEntries = maxEntries;
        this.maxChars = maxChars;
        this.map = new LinkedHashMap<>(Math.min(maxEntries, 64), 0.75f, true);
    }

    @Override
    public synchronized void add(String clsFullName, ICodeInfo codeInfo) {
        if (clsFullName == null || codeInfo == null) {
            return;
        }
        if (codeInfo == ICodeInfo.EMPTY) {
            remove(clsFullName);
            return;
        }
        ICodeInfo previous = map.put(clsFullName, codeInfo);
        if (previous != null) {
            currentChars -= codeLength(previous);
        }
        currentChars += codeLength(codeInfo);
        evictIfNeeded();
    }

    @Override
    public synchronized void remove(String clsFullName) {
        if (clsFullName == null) {
            return;
        }
        ICodeInfo removed = map.remove(clsFullName);
        if (removed != null) {
            currentChars = Math.max(0L, currentChars - codeLength(removed));
        }
    }

    @Override
    public synchronized ICodeInfo get(String clsFullName) {
        if (clsFullName == null) {
            return ICodeInfo.EMPTY;
        }
        ICodeInfo info = map.get(clsFullName);
        return info != null ? info : ICodeInfo.EMPTY;
    }

    @Override
    public synchronized String getCode(String clsFullName) {
        if (clsFullName == null) {
            return null;
        }
        ICodeInfo info = map.get(clsFullName);
        return info != null ? info.getCodeStr() : null;
    }

    @Override
    public synchronized boolean contains(String clsFullName) {
        return clsFullName != null && map.containsKey(clsFullName);
    }

    public synchronized int entryCount() {
        return map.size();
    }

    public synchronized long totalChars() {
        return currentChars;
    }

    public synchronized void clear() {
        map.clear();
        currentChars = 0L;
    }

    @Override
    public synchronized void close() {
        clear();
    }

    private void evictIfNeeded() {
        Iterator<Map.Entry<String, ICodeInfo>> iterator = map.entrySet().iterator();
        while (iterator.hasNext() && (map.size() > maxEntries || (currentChars > maxChars && map.size() > 1))) {
            Map.Entry<String, ICodeInfo> eldest = iterator.next();
            currentChars = Math.max(0L, currentChars - codeLength(eldest.getValue()));
            iterator.remove();
        }
    }

    private static long codeLength(ICodeInfo info) {
        if (info == null) {
            return 0L;
        }
        String code = info.getCodeStr();
        return code != null ? code.length() : 0L;
    }
}
