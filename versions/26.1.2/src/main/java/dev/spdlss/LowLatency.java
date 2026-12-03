package dev.spdlss;

import org.lwjgl.opengl.GL33C;

import java.util.concurrent.locks.LockSupport;

/**
 * Reflex-style low-latency frame pacing for OpenGL, plus latency measurement.
 *
 * NVIDIA's Reflex SDK only drives D3D11/D3D12/Vulkan swap chains; Minecraft 1.21 presents through OpenGL, so the
 * same idea is implemented here with GL fences and GPU timestamps:
 *
 *  - every frame gets a GPU timestamp at its start (right after input is polled) and at its end (before SwapBuffers),
 *    plus a fence. From those we know when the GPU really finished each frame, in CPU time.
 *  - latency = GPU-done(frame) - input-sample(frame): the time between reading mouse/keyboard and the frame being
 *    fully rendered (display scan-out comes on top and is the same for all modes).
 *  - ON:    before input is polled, sleep so the CPU finishes submitting the next frame just as the GPU becomes free
 *           (predicted from measured GPU busy time and CPU frame time). The render queue stays empty, FPS stays.
 *  - ULTRA: wait until the previous frame is completely done on the GPU. Lowest latency, may cost some FPS.
 *
 * Hooks (RenderSystem.flipFrame): {@link #endFrame()} before glfwSwapBuffers, {@link #beginFrame()} before the
 * post-swap glfwPollEvents.
 */
public final class LowLatency {
    private LowLatency() {}

    private static final int RING = 8;
    private static final int HIST = 240;

    private static boolean glReady, broken;
    private static final int[] qStart = new int[RING], qEnd = new int[RING];
    private static final long[] fence = new long[RING], cpuStart = new long[RING], cpuSwap = new long[RING];
    private static final boolean[] pending = new boolean[RING];
    private static long frameIdx;          // index of the frame being built
    private static long oldestPending;     // first frame index that may still be pending
    private static boolean building;

    // estimates (ns)
    private static double gpuBusy = 8e6, cpuTime = 5e6, cpuDev = 1e6, gpuDev = 1e6;
    private static long lastDoneIdx = -1, lastDoneEndCpu;
    private static long lastGpuEnd;
    private static int samples;

    // published stats
    public static volatile double latencyMs, latencyP95Ms, gpuMs, cpuMs, frameMs, sleepMs;
    private static double sleepAcc;
    private static long lastStatsFrame;
    public static final float[] histLatency = new float[HIST];
    public static final float[] histFrame = new float[HIST];
    public static volatile int histPos;
    private static long prevFrameStartCpu;

    // benchmark accumulators (reset by SPBench)
    public static volatile double benchLatencySum;
    public static volatile long benchLatencyCount;

    public static void resetBench() { benchLatencySum = 0; benchLatencyCount = 0; }

    private static void initGl() {
        GL33C.glGenQueries(qStart);
        GL33C.glGenQueries(qEnd);
        glReady = true;
    }

    /** Before glfwSwapBuffers: the frame's GL commands are all issued. */
    public static void endFrame() {
        if (broken || !building) return;
        try {
            int s = (int) (frameIdx % RING);
            GL33C.glQueryCounter(qEnd[s], GL33C.GL_TIMESTAMP);
            fence[s] = GL33C.glFenceSync(GL33C.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
            cpuSwap[s] = System.nanoTime();
            pending[s] = true;
            frameIdx++;
            building = false;
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Before the post-swap glfwPollEvents: optionally sleep, then mark the input-sample point of the next frame. */
    public static void beginFrame() {
        if (broken) return;
        try {
            if (!glReady) initGl();
            collect();
            long slept = pace();
            sleepAcc += slept;

            int s = (int) (frameIdx % RING);
            if (pending[s]) drop(s);  // ring overflow: GPU is more than RING frames behind
            long now = System.nanoTime();
            cpuStart[s] = now;
            GL33C.glQueryCounter(qStart[s], GL33C.GL_TIMESTAMP);
            building = true;
            if (prevFrameStartCpu != 0) frameMs = ema(frameMs, (now - prevFrameStartCpu) / 1e6, 0.1);
            prevFrameStartCpu = now;
        } catch (Throwable t) {
            fail(t);
        }
    }

    private static void collect() {
        long gpuNow = GL33C.glGetInteger64(GL33C.GL_TIMESTAMP);
        long cpuNow = System.nanoTime();
        long offset = gpuNow - cpuNow;
        while (oldestPending < frameIdx) {
            int s = (int) (oldestPending % RING);
            if (!pending[s]) { oldestPending++; continue; }
            if (GL33C.glGetQueryObjecti(qEnd[s], GL33C.GL_QUERY_RESULT_AVAILABLE) == 0) break;
            long start = GL33C.glGetQueryObjecti64(qStart[s], GL33C.GL_QUERY_RESULT);
            long end = GL33C.glGetQueryObjecti64(qEnd[s], GL33C.GL_QUERY_RESULT);
            GL33C.glDeleteSync(fence[s]);
            fence[s] = 0;
            pending[s] = false;

            long endCpu = end - offset;
            double lat = (endCpu - cpuStart[s]) / 1e6;
            double busy = end - Math.max(start, lastGpuEnd);
            lastGpuEnd = end;
            if (busy > 0 && busy < 2e8) {
                if (samples > 0) gpuDev = ema(gpuDev, Math.abs(busy - gpuBusy), 0.1);
                gpuBusy = samples == 0 ? busy : ema(gpuBusy, busy, 0.15);
            }
            double cpu = cpuSwap[s] - cpuStart[s];
            if (cpu > 0 && cpu < 5e8) {
                if (samples > 0) cpuDev = ema(cpuDev, Math.abs(cpu - cpuTime), 0.1);
                cpuTime = samples == 0 ? cpu : ema(cpuTime, cpu, 0.15);
            }
            if (lat > 0 && lat < 1000) {
                latencyMs = samples == 0 ? lat : ema(latencyMs, lat, 0.08);
                int p = histPos;
                histLatency[p] = (float) lat;
                histFrame[p] = (float) frameMs;
                histPos = (p + 1) % HIST;
                benchLatencySum += lat;
                benchLatencyCount++;
            }
            samples++;
            lastDoneIdx = oldestPending;
            lastDoneEndCpu = endCpu;
            oldestPending++;
        }
        gpuMs = gpuBusy / 1e6;
        cpuMs = cpuTime / 1e6;
        if (frameIdx - lastStatsFrame >= 30) {
            sleepMs = sleepAcc / 1e6 / Math.max(1, frameIdx - lastStatsFrame);
            sleepAcc = 0;
            lastStatsFrame = frameIdx;
            latencyP95Ms = percentile(histLatency, 0.95);
        }
    }

    /** @return nanoseconds slept */
    private static long pace() {
        Config.Reflex mode = Config.reflex;
        if (mode == Config.Reflex.OFF || frameIdx == 0) return 0;
        if (FrameGen.presenting()) return 0;   // NVIDIA Reflex (Streamline) paces the frame instead
        long t0 = System.nanoTime();
        if (mode == Config.Reflex.ULTRA) {
            int s = (int) ((frameIdx - 1) % RING);
            if (pending[s] && fence[s] != 0) {
                GL33C.glClientWaitSync(fence[s], GL33C.GL_SYNC_FLUSH_COMMANDS_BIT, 50_000_000L);
                collect();
            }
            return System.nanoTime() - t0;
        }
        if (samples < 20) return 0;
        // predict when the GPU finishes everything submitted so far
        double f = lastDoneIdx >= 0 ? lastDoneEndCpu : t0;
        for (long i = Math.max(lastDoneIdx + 1, frameIdx - RING + 1); i < frameIdx; i++) {
            int s = (int) (i % RING);
            if (!pending[s]) continue;
            f = Math.max(cpuSwap[s] + 250_000.0, f + gpuBusy);
        }
        // keep the GPU fed: budget for a slower-than-average CPU frame and a faster-than-average GPU frame
        double margin = 250_000.0 + 1.5 * cpuDev + 1.0 * gpuDev;
        long wait = (long) (f - cpuTime - margin) - t0;
        if (wait < 100_000L) return 0;
        wait = Math.min(wait, 30_000_000L);
        sleep(wait);
        return System.nanoTime() - t0;
    }

    private static void sleep(long nanos) {
        if (NativeDlss.isLoaded()) {
            NativeDlss.nativePreciseSleep(nanos);
        } else {
            long end = System.nanoTime() + nanos;
            if (nanos > 1_500_000L) LockSupport.parkNanos(nanos - 1_000_000L);
            while (System.nanoTime() < end) Thread.onSpinWait();
        }
    }

    private static void drop(int s) {
        if (fence[s] != 0) GL33C.glDeleteSync(fence[s]);
        fence[s] = 0;
        pending[s] = false;
    }

    private static void fail(Throwable t) {
        broken = true;
        SpDlss.LOG.error("SP-DLSS: low-latency pacer disabled", t);
    }

    private static double ema(double a, double b, double k) { return a + (b - a) * k; }

    private static double percentile(float[] h, double q) {
        float[] c = h.clone();
        java.util.Arrays.sort(c);
        int nz = 0;
        while (nz < c.length && c[nz] <= 0f) nz++;
        if (nz >= c.length) return 0;
        int i = nz + (int) Math.round((c.length - 1 - nz) * q);
        return c[Math.min(c.length - 1, i)];
    }

    public static boolean isWorking() { return glReady && !broken && samples > 0; }
}
