package dev.spbench;

import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;

import java.util.*;

/** GPU (GL_TIMESTAMP, nest-safe) + CPU timing of labelled sections, resolved asynchronously. */
public final class GpuTimer {
    private static final Map<String, int[]> open = new HashMap<>();
    private static final Map<String, Long> cpuStart = new HashMap<>();
    private static final ArrayDeque<Object[]> pending = new ArrayDeque<>();
    private static final Map<String, List<Float>> gpu = new TreeMap<>(), cpu = new TreeMap<>();
    static volatile boolean enabled;

    public static void begin(String key) {
        if (!enabled) return;
        int q = GL15.glGenQueries();
        GL33.glQueryCounter(q, GL33.GL_TIMESTAMP);
        open.put(key, new int[]{q});
        cpuStart.put(key, System.nanoTime());
    }

    public static void end(String key) {
        if (!enabled) return;
        int[] o = open.remove(key);
        Long c = cpuStart.remove(key);
        if (o == null) return;
        int q2 = GL15.glGenQueries();
        GL33.glQueryCounter(q2, GL33.GL_TIMESTAMP);
        pending.add(new Object[]{key, o[0], q2});
        if (c != null) cpu.computeIfAbsent(key, k -> new ArrayList<>()).add((System.nanoTime() - c) / 1e6f);
    }

    /** Call once per frame on the render thread. */
    static void poll() {
        int guard = 64;
        while (!pending.isEmpty() && guard-- > 0) {
            Object[] p = pending.peek();
            int q2 = (int) p[2];
            if (GL15.glGetQueryObjecti(q2, GL15.GL_QUERY_RESULT_AVAILABLE) == 0) break;
            pending.poll();
            int q1 = (int) p[1];
            long t1 = GL33.glGetQueryObjecti64(q1, GL15.GL_QUERY_RESULT);
            long t2 = GL33.glGetQueryObjecti64(q2, GL15.GL_QUERY_RESULT);
            GL15.glDeleteQueries(q1);
            GL15.glDeleteQueries(q2);
            gpu.computeIfAbsent((String) p[0], k -> new ArrayList<>()).add((t2 - t1) / 1e6f);
        }
    }

    static void reset() { gpu.clear(); cpu.clear(); }

    static Map<String, Object> summary() {
        Map<String, Object> m = new LinkedHashMap<>();
        for (var e : gpu.entrySet()) m.put(e.getKey() + "_gpuMs", SPBench.stats(e.getValue()));
        for (var e : cpu.entrySet()) m.put(e.getKey() + "_cpuMs", SPBench.stats(e.getValue()));
        return m;
    }
}
