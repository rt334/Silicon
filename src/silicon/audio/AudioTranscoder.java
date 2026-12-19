package silicon.audio;

import arc.Core;
import arc.files.Fi;
import arc.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 通用音频转码器：把任意格式解码成 PCM WAV，交给 SoLoud 播放。
 * <p>
 * 线程模型：转码在单线程守护线程池上排队执行，完成后经 {@code Core.app.post} 回主线程回调；
 * 同一 hash 的并发请求合并回调（不丢回调、不并发改写同一产物）。
 * 所有 {@code Core.settings} 读取在提交前由主线程快照，后台线程不触碰非线程安全的 Arc 设置表。
 */
public class AudioTranscoder {
    /** 设置项：用户可显式指定 ffmpeg 可执行文件路径 */
    public static final String CFG_FFMPEG = "musicplayer.ffmpeg";
    /** 设置项：单曲 WAV 体积上限（MB）。超过就降采样，把长曲目压回缓存预算内 */
    public static final String CFG_MAX_WAV_MB = "musicplayer.maxwavmb";
    /** 上限默认值与滑杆范围（MB） */
    public static final int DEFAULT_MAX_WAV_MB = (int) (WavDownsampler.MAX_BYTES / 1048576L);
    public static final int MIN_MAX_WAV_MB = 64;
    public static final int MAX_MAX_WAV_MB = 512;
    /** 单次转码超时（毫秒） */
    private static final long TIMEOUT_MS = 5 * 60 * 1000L;
    /** 魔数探测读取头长度（Ogg Opus 需要 >=36 字节检查偏移 28 处的 OpusHead） */
    private static final int HEAD_PROBE_BYTES = 36;

    /** 正在转码的 hash → 进度(0..1)，未知为 -1 */
    private static final ConcurrentHashMap<String, Float> progress = new ConcurrentHashMap<>();
    /** hash → 排队/执行中的回调列表（去重且不丢后续调用方回调） */
    private static final ConcurrentHashMap<String, List<Waiter>> queued = new ConcurrentHashMap<>();
    /** hash → 已提交任务 Future（用于 cancelAll 中断纯 Java 解码或取消排队任务） */
    private static final ConcurrentHashMap<String, Future<?>> futures = new ConcurrentHashMap<>();
    /** hash → 正在运行的 FFmpeg 进程（用于取消/超时强杀） */
    private static final ConcurrentHashMap<String, Process> running = new ConcurrentHashMap<>();
    /** hash → 已在某 maxWavBytes 预算下尝试过降采样但仍无法压入预算（防无限降采样死循环） */
    private static final ConcurrentHashMap<String, Long> shrinkAttemptedBudget = new ConcurrentHashMap<>();
    /** 取消代际号：cancelAll() 递增，在途旧任务完成后据此放弃写回与回调 */
    private static final AtomicLong cancelGen = new AtomicLong(0L);
    /** FFmpeg 探测代际号：resetProbe() 递增，防旧探测结果覆盖新设置 */
    private static final AtomicLong probeGen = new AtomicLong(0L);

    private static final ExecutorService pool = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "silicon-music-transcode");
        t.setDaemon(true);
        return t;
    });
    private static final ScheduledExecutorService watchdog = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "silicon-music-watchdog");
        t.setDaemon(true);
        return t;
    });

    /** null=未探测，TRUE/FALSE=已探测 */
    private static volatile Boolean available;
    private static volatile String resolvedPath;
    /** 探测是否正在进行（避免重复排队） */
    private static volatile boolean probing;

    private static final class Waiter {
        final Runnable onReady;
        final Consumer<String> onFail;

        Waiter(Runnable onReady, Consumer<String> onFail) {
            this.onReady = onReady;
            this.onFail = onFail;
        }
    }

    private AudioTranscoder() {}

    /**
     * 当前生效的单曲 WAV 体积上限（字节）：读设置并夹取在 [{@link #MIN_MAX_WAV_MB}, {@link #MAX_MAX_WAV_MB}] MB。
     * 必须在主线程调用（后台任务使用提交前快照值）。
     */
    public static long maxWavBytes() {
        int mb = DEFAULT_MAX_WAV_MB;
        try {
            mb = Core.settings.getInt(CFG_MAX_WAV_MB, DEFAULT_MAX_WAV_MB);
        } catch (Exception ignored) {
        }
        if (mb < MIN_MAX_WAV_MB) mb = MIN_MAX_WAV_MB;
        if (mb > MAX_MAX_WAV_MB) mb = MAX_MAX_WAV_MB;
        return mb * 1024L * 1024L;
    }

    /** 该 hash 在当前 maxBytes 预算下是否还需要尝试降采样（防已达最低采样率的长曲死循环） */
    public static boolean shouldTryShrink(String hash, long maxBytes) {
        if (hash == null) return false;
        Long prev = shrinkAttemptedBudget.get(hash);
        return prev == null || prev.longValue() > maxBytes;
    }

    /** 倒放转码任务在并发队列中的键名（与正向转码 hash 隔离） */
    public static String reverseKey(String hash) {
        return hash + ".rev";
    }

    /** 是否正在转码该 hash（含倒放 WAV 生成，供 UI 显示「转码中」） */
    public static boolean isTranscoding(String hash) {
        return hash != null && (progress.containsKey(hash) || progress.containsKey(reverseKey(hash)));
    }

    /** 转码进度 0..1；-1 表示未知 */
    public static float transcodeProgress(String hash) {
        if (hash == null) return -1f;
        Float p = progress.get(hash);
        if (p == null) p = progress.get(reverseKey(hash));
        return p == null ? -1f : p;
    }

    /** 读取用户配置的 ffmpeg 路径（主线程安全快照） */
    private static String readConfiguredFfmpeg() {
        try {
            String s = Core.settings.getString(CFG_FFMPEG, "");
            return s == null ? "" : s.trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * 解析可用的 ffmpeg：设置项 → PATH。结果缓存，绝不阻塞调用线程。
     */
    public static String ffmpegPath() {
        String cached = ffmpegPathCached();
        if (cached != null || available != null) return cached;
        if (!probing) {
            probing = true;
            final String configured = readConfiguredFfmpeg();
            final long gen = probeGen.get();
            Thread th = new Thread(() -> {
                try {
                    String r = ffmpegPathBlocking(configured, gen);
                    Log.info("[Music] ffmpeg probe finished: " + (r == null ? "not found" : r));
                } finally {
                    probing = false;
                }
            }, "silicon-ffmpeg-probe");
            th.setDaemon(true);
            th.start();
        }
        return null;
    }

    private static String ffmpegPathCached() {
        return available == null ? null : resolvedPath;
    }

    private static String ffmpegPathBlocking(String configured, long gen) {
        if (available != null && probeGen.get() == gen) return resolvedPath;
        String found = null;
        if (configured != null && !configured.isEmpty()) {
            if (probe(configured)) {
                found = configured;
            } else {
                Log.warn("[SiliconMusic] configured ffmpeg not usable: " + configured);
            }
        }
        if (found == null) {
            for (String cand : new String[]{"ffmpeg", "ffmpeg.exe"}) {
                if (probe(cand)) {
                    found = cand;
                    break;
                }
            }
        }
        if (probeGen.get() == gen) {
            resolvedPath = found;
            available = found != null ? Boolean.TRUE : Boolean.FALSE;
        }
        return found;
    }

    public static boolean isAvailable() {
        return ffmpegPath() != null;
    }

    /** FFmpeg 是否尚未完成首次探测 */
    public static boolean isProbePending() {
        return available == null;
    }

    /** 该文件是否由「本机能力」解码成 WAV：内置纯 Java 解码器优先，其余格式走 FFmpeg（首次探测中亦放行到后台判定） */
    public static boolean canHandle(Fi src) {
        if (src == null) return false;
        try {
            java.io.File f = src.file();
            byte[] head = silicon.audio.decode.InternalDecoders.readHead(f, HEAD_PROBE_BYTES);
            if (silicon.audio.decode.InternalDecoders.supports(src.name(), head)) return true;
        } catch (Exception ignored) {
        }
        return ffmpegPath() != null || available == null;
    }

    /** 该文件能否生成帧级倒序 WAV：已是 PCM WAV，或具备解码为 WAV 的能力（内置解码器 / FFmpeg） */
    public static boolean canProduceReverseWav(Fi src) {
        if (src == null) return false;
        String name = src.name();
        if (name != null && name.toLowerCase(java.util.Locale.ROOT).endsWith(".wav")) return true;
        return canHandle(src);
    }

    /** 重新探测（用户在设置里改了路径后调用） */
    public static synchronized void resetProbe() {
        probeGen.incrementAndGet();
        available = null;
        resolvedPath = null;
    }

    private static boolean probe(String exe) {
        try {
            Process p = new ProcessBuilder(exe, "-version").redirectErrorStream(true).start();
            long deadline = System.currentTimeMillis() + 1500L;
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                while (System.currentTimeMillis() < deadline) {
                    if (r.ready()) {
                        r.readLine();
                    } else if (!p.isAlive()) {
                        break;
                    } else {
                        Thread.sleep(20L);
                    }
                }
            }
            if (p.isAlive()) {
                p.destroyForcibly();
                return false;
            }
            return p.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 请求把 src 转成 WAV（异步、按 hash 去重并合并所有调用方回调）。
     */
    public static void request(Fi src, String hash, Runnable onReady, Consumer<String> onFail) {
        if (src == null || hash == null || !MusicNetwork.isValidHash(hash)) {
            postFail(onFail, "invalid source");
            return;
        }
        final Fi out = MusicPlayer.wavCacheFile(hash + ".wav");
        final Fi tmp = MusicPlayer.wavCacheFile(hash + ".part");
        if (out == null || tmp == null) {
            postFail(onFail, "no cache dir");
            return;
        }
        // 主线程快照所有设置，后台线程不再访问 Core.settings
        final long budgetBytes = maxWavBytes();
        final String configuredFfmpeg = readConfiguredFfmpeg();
        final long pGen = probeGen.get();
        final long gen = cancelGen.get();

        // 若该 hash 已有排队/运行中的任务（无论首次转码还是缓存降采样），直接追加回调，绝不提前触发 onReady 竞争文件
        if (attachToExisting(hash, onReady, onFail)) {
            return;
        }

        if (out.exists() && out.length() > 44) {
            boolean inUse = MusicPlayer.isHashInUse(hash);
            if (!inUse && out.length() > budgetBytes && shouldTryShrink(hash, budgetBytes)) {
                List<Waiter> list = createWaiterList(onReady, onFail);
                List<Waiter> prev = queued.putIfAbsent(hash, list);
                if (prev != null) {
                    synchronized (prev) { prev.add(new Waiter(onReady, onFail)); }
                    return;
                }
                progress.put(hash, -1f);
                Future<?> f = pool.submit(() -> {
                    try {
                        WavDownsampler.Result r = WavDownsampler.shrinkIfNeeded(out.file(), budgetBytes);
                        Log.info("[Music] cached wav downsample hash=" + hash + " -> " + r.text);
                        if (out.exists() && out.length() > budgetBytes) {
                            shrinkAttemptedBudget.put(hash, budgetBytes);
                        } else {
                            shrinkAttemptedBudget.remove(hash);
                        }
                    } catch (Throwable e) {
                        shrinkAttemptedBudget.put(hash, budgetBytes);
                        Log.warn("[SiliconMusic] cached wav downsample failed: " + e);
                    }
                    finishSuccess(hash, gen, false);
                });
                futures.put(hash, f);
                return;
            }
            if (onReady != null) Core.app.post(onReady);
            return;
        }

        if (!canHandle(src)) {
            postFail(onFail, "no decoder");
            return;
        }

        List<Waiter> list = createWaiterList(onReady, onFail);
        List<Waiter> prev = queued.putIfAbsent(hash, list);
        if (prev != null) {
            synchronized (prev) { prev.add(new Waiter(onReady, onFail)); }
            return;
        }
        progress.put(hash, -1f);

        Future<?> f = pool.submit(() -> {
            if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                cleanupQuiet(hash, gen, tmp);
                return;
            }
            Log.info("[Music] transcode worker start hash=" + hash + " src=" + src.absolutePath());
            try {
                decodeToWavBlocking(src, hash, hash, tmp, out, budgetBytes, configuredFfmpeg, pGen, gen);
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    cleanupQuiet(hash, gen, tmp);
                    return;
                }
                Log.info("[Music] transcode done hash=" + hash + " bytes=" + out.length());
                finishSuccess(hash, gen, true);
            } catch (Throwable e) {
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    cleanupQuiet(hash, gen, tmp);
                    return;
                }
                finishFailure(hash, gen, tmp, String.valueOf(e.getMessage()));
            }
        });
        futures.put(hash, f);
    }

    /** 允许普通 16 位 hex hash 与内置曲目键（int-*）作为缓存文件名，阻断路径穿越 */
    static boolean isValidCacheKey(String hash) {
        if (hash == null || hash.isEmpty()) return false;
        if (MusicNetwork.isValidHash(hash)) return true;
        if (!hash.startsWith("int-") || hash.length() > 36) return false;
        for (int i = 4; i < hash.length(); i++) {
            char c = hash.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_' || c == '-';
            if (!ok) return false;
        }
        return hash.length() > 4;
    }

    /**
     * 请求生成采样帧级倒序 WAV（{@code cache/music/wav/<hash>.rev.wav}），供 SoLoud 顺播实现零卡顿真倒放。
     * 若正向 WAV 尚不存在，会先走与 {@link #request} 相同的解码流程生成正向 WAV 再倒序。
     */
    public static void requestReverse(Fi src, String hash, Runnable onReady, Consumer<String> onFail) {
        if (src == null || !isValidCacheKey(hash)) {
            postFail(onFail, "invalid source");
            return;
        }
        final Fi revOut = MusicPlayer.wavCacheFile(hash + ".rev.wav");
        final Fi revTmp = MusicPlayer.wavCacheFile(hash + ".rev.part");
        final Fi fwdOut = MusicPlayer.wavCacheFile(hash + ".wav");
        final Fi fwdTmp = MusicPlayer.wavCacheFile(hash + ".part");
        if (revOut == null || revTmp == null || fwdOut == null || fwdTmp == null) {
            postFail(onFail, "no cache dir");
            return;
        }
        final String revKey = reverseKey(hash);
        final long budgetBytes = maxWavBytes();
        final String configuredFfmpeg = readConfiguredFfmpeg();
        final long pGen = probeGen.get();
        final long gen = cancelGen.get();

        if (attachToExisting(revKey, onReady, onFail)) {
            return;
        }
        if (revOut.exists() && revOut.length() > 44) {
            if (onReady != null) Core.app.post(onReady);
            return;
        }
        if (!canProduceReverseWav(src) && !(fwdOut.exists() && fwdOut.length() > 44)) {
            postFail(onFail, "no decoder for reverse");
            return;
        }

        List<Waiter> list = createWaiterList(onReady, onFail);
        List<Waiter> prev = queued.putIfAbsent(revKey, list);
        if (prev != null) {
            synchronized (prev) { prev.add(new Waiter(onReady, onFail)); }
            return;
        }
        progress.put(revKey, -1f);

        Future<?> f = pool.submit(() -> {
            if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                cleanupQuiet(revKey, gen, revTmp);
                return;
            }
            Log.info("[Music] reverse wav worker start hash=" + hash + " src=" + src.absolutePath());
            try {
                java.io.File forwardWav;
                if (src.name() != null && src.name().toLowerCase(java.util.Locale.ROOT).endsWith(".wav")
                        && WavDownsampler.durationSeconds(src.file()) > 0f) {
                    if (src.length() > budgetBytes) {
                        if (fwdTmp.exists()) fwdTmp.delete();
                        WavDownsampler.Result shrink = WavDownsampler.shrinkToCopy(src.file(), fwdTmp.file(), budgetBytes);
                        if (shrink.changed && fwdTmp.exists() && fwdTmp.length() > 44) {
                            Log.info("[Music] reverse source wav shrunk hash=" + hash + " " + shrink.text);
                            if (fwdOut.exists()) fwdOut.delete();
                            fwdTmp.moveTo(fwdOut);
                            forwardWav = fwdOut.file();
                        } else {
                            if (fwdTmp.exists()) fwdTmp.delete();
                            forwardWav = src.file();
                        }
                    } else {
                        forwardWav = src.file();
                    }
                } else if (fwdOut.exists() && fwdOut.length() > 44) {
                    if (fwdOut.length() > budgetBytes && !MusicPlayer.isHashInUse(hash) && shouldTryShrink(hash, budgetBytes)) {
                        WavDownsampler.Result shrink = WavDownsampler.shrinkIfNeeded(fwdOut.file(), budgetBytes);
                        Log.info("[Music] reverse cached fwd wav shrunk hash=" + hash + " " + shrink.text);
                    }
                    forwardWav = fwdOut.file();
                } else {
                    decodeToWavBlocking(src, hash, revKey, fwdTmp, fwdOut, budgetBytes, configuredFfmpeg, pGen, gen);
                    if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                        cleanupQuiet(revKey, gen, revTmp);
                        return;
                    }
                    forwardWav = fwdOut.file();
                }

                if (revTmp.exists()) revTmp.delete();
                revOut.parent().mkdirs();
                boolean ok = WavReverser.reverseWav(forwardWav, revTmp.file(), pct -> {
                    if (gen == cancelGen.get()) {
                        progress.put(revKey, Math.max(0f, Math.min(1f, pct / 100f)));
                    }
                });
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    cleanupQuiet(revKey, gen, revTmp);
                    return;
                }
                if (!ok || !revTmp.exists() || revTmp.length() <= 44) {
                    throw new IllegalStateException("empty reversed wav");
                }
                if (revTmp.length() > budgetBytes) {
                    WavDownsampler.Result shrink = WavDownsampler.shrinkIfNeeded(revTmp.file(), budgetBytes);
                    if (shrink.changed) {
                        Log.info("[Music] reverse wav shrunk hash=" + hash + " " + shrink.text);
                    }
                }
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    cleanupQuiet(revKey, gen, revTmp);
                    return;
                }
                if (revOut.exists()) revOut.delete();
                revTmp.moveTo(revOut);
                Log.info("[Music] reverse wav done hash=" + hash + " bytes=" + revOut.length());
                finishSuccess(revKey, gen, true);
            } catch (Throwable e) {
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    cleanupQuiet(revKey, gen, revTmp);
                    return;
                }
                finishFailure(revKey, gen, revTmp, String.valueOf(e.getMessage()));
            }
        });
        futures.put(revKey, f);
    }

    /** 在转码工作线程内同步将 src 解码（内置解码器优先，失败回退 FFmpeg）并按预算降采样后落盘到 out */
    private static void decodeToWavBlocking(
            Fi src, String hash, String jobKey, Fi tmp, Fi out,
            long budgetBytes, String configuredFfmpeg, long pGen, long gen) throws Exception {
        Process p = null;
        ScheduledFuture<?> killTask = null;
        try {
            if (tmp.exists()) tmp.delete();
            out.parent().mkdirs();

            // 1) 纯 Java 解码器优先：mp3/flac/m4a/aac/opus 不需要外部程序，跨平台一致
            boolean done = false;
            try {
                java.io.File srcFile = src.file();
                java.io.File tmpFile = tmp.file();
                byte[] head = silicon.audio.decode.InternalDecoders.readHead(srcFile, HEAD_PROBE_BYTES);
                if (silicon.audio.decode.InternalDecoders.supports(src.name(), head)) {
                    done = silicon.audio.decode.InternalDecoders.decode(srcFile, tmpFile, src.name(), head,
                            pct -> {
                                if (gen == cancelGen.get()) {
                                    progress.put(jobKey, Math.max(0f, Math.min(1f, pct / 100f)));
                                }
                            });
                }
            } catch (Throwable e) {
                Log.warn("[SiliconMusic] internal decode error: " + e.getMessage());
            }
            if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) return;
            Log.info("[Music] internal decode result=" + done + " hash=" + hash);
            if (!done && silicon.audio.decode.InternalDecoders.lastError() != null) {
                Log.warn("[SiliconMusic] internal decode failed: " + silicon.audio.decode.InternalDecoders.lastError());
            }

            // 2) 内置解码器不匹配/失败 → 交给 FFmpeg（worker 内允许阻塞解析首次探测）
            if (!done) {
                String exe = ffmpegPathBlocking(configuredFfmpeg, pGen);
                if (exe == null) throw new IllegalStateException("no decoder for this format");
                if (tmp.exists()) tmp.delete();
                float ffmpegTotal = silicon.audio.decode.TrackProbe.durationSeconds(src.file());
                String canonicalInput = "file:" + src.file().getCanonicalPath();
                ProcessBuilder pb = new ProcessBuilder(
                        exe, "-hide_banner", "-nostdin", "-v", "error", "-y",
                        "-protocol_whitelist", "file",
                        "-i", canonicalInput,
                        "-vn", "-map_metadata", "-1", "-c:a", "pcm_s16le",
                        "-f", "wav",
                        "-progress", "pipe:1", "-nostats",
                        tmp.absolutePath());
                pb.redirectErrorStream(true);
                p = pb.start();
                final Process proc = p;
                running.put(jobKey, proc);
                long deadline = System.currentTimeMillis() + TIMEOUT_MS;
                // 独立看门狗到点强杀，防止 FFmpeg 卡住不输出换行导致 readLine() 永久阻塞转码线程
                killTask = watchdog.schedule(() -> {
                    try {
                        if (proc.isAlive()) proc.destroyForcibly();
                    } catch (Throwable ignored) {
                    }
                }, TIMEOUT_MS, TimeUnit.MILLISECONDS);

                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                            proc.destroyForcibly();
                            break;
                        }
                        if (line.startsWith("out_time_ms=")) {
                            try {
                                // FFmpeg -progress 的 out_time_ms 单位实为微秒（μs），非毫秒
                                double us = Double.parseDouble(line.substring("out_time_ms=".length()).trim());
                                if (ffmpegTotal > 0f && us >= 0) {
                                    progress.put(jobKey, (float) Math.min(1.0, (us / 1_000_000.0) / ffmpegTotal));
                                } else {
                                    progress.put(jobKey, -1f);
                                }
                            } catch (Exception ignored) {
                            }
                        }
                        if (System.currentTimeMillis() > deadline) {
                            proc.destroyForcibly();
                            break;
                        }
                    }
                }
                if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) {
                    if (proc.isAlive()) proc.destroyForcibly();
                    return;
                }
                long remainMs = Math.max(1L, deadline - System.currentTimeMillis());
                if (!proc.waitFor(remainMs, TimeUnit.MILLISECONDS)) {
                    proc.destroyForcibly();
                    throw new IllegalStateException("timeout");
                }
                int code = proc.exitValue();
                if (code != 0) throw new IllegalStateException("ffmpeg exit " + code);
            }

            if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) return;
            if (!tmp.exists() || tmp.length() <= 44) throw new IllegalStateException("empty output");

            WavDownsampler.Result shrink = WavDownsampler.shrinkIfNeeded(tmp.file(), budgetBytes);
            if (shrink.changed) {
                Log.info("[Music] long track downsample hash=" + hash + " " + shrink.text);
            }
            if (tmp.length() > budgetBytes) {
                shrinkAttemptedBudget.put(hash, budgetBytes);
            } else {
                shrinkAttemptedBudget.remove(hash);
            }
            if (gen != cancelGen.get() || Thread.currentThread().isInterrupted()) return;
            if (out.exists()) out.delete();
            tmp.moveTo(out);
        } catch (Throwable e) {
            if (p != null && p.isAlive()) p.destroyForcibly();
            if (tmp.exists()) {
                try { tmp.delete(); } catch (Exception ignored) {}
            }
            if (e instanceof Exception) throw (Exception) e;
            throw new RuntimeException(e);
        } finally {
            running.remove(jobKey);
            if (killTask != null) killTask.cancel(false);
        }
    }

    private static boolean attachToExisting(String hash, Runnable onReady, Consumer<String> onFail) {
        List<Waiter> existing = queued.get(hash);
        if (existing == null) return false;
        synchronized (existing) {
            if (queued.get(hash) != existing) return false;
            existing.add(new Waiter(onReady, onFail));
            return true;
        }
    }

    private static List<Waiter> createWaiterList(Runnable onReady, Consumer<String> onFail) {
        List<Waiter> list = new ArrayList<>(2);
        list.add(new Waiter(onReady, onFail));
        return list;
    }

    private static void finishSuccess(String hash, long gen, boolean enforceBudget) {
        if (gen != cancelGen.get()) return;
        progress.remove(hash);
        running.remove(hash);
        futures.remove(hash);
        List<Waiter> list = queued.remove(hash);
        List<Waiter> snapshot;
        if (list != null) {
            synchronized (list) { snapshot = new ArrayList<>(list); }
        } else {
            snapshot = null;
        }
        Core.app.post(() -> {
            if (enforceBudget) {
                try { MusicPlayer.enforceCacheBudget(); } catch (Throwable ignored) {}
            }
            if (gen != cancelGen.get() || snapshot == null) return;
            for (Waiter w : snapshot) {
                if (w.onReady != null) w.onReady.run();
            }
        });
    }

    private static void finishFailure(String hash, long gen, Fi tmp, String msg) {
        if (gen != cancelGen.get()) {
            cleanupQuiet(hash, gen, tmp);
            return;
        }
        progress.remove(hash);
        running.remove(hash);
        futures.remove(hash);
        List<Waiter> list = queued.remove(hash);
        try {
            if (tmp != null && tmp.exists()) tmp.delete();
        } catch (Exception ignored) {
        }
        Log.warn("[SiliconMusic] transcode failed for " + hash + ": " + msg);
        List<Waiter> snapshot;
        if (list != null) {
            synchronized (list) { snapshot = new ArrayList<>(list); }
        } else {
            snapshot = null;
        }
        Core.app.post(() -> {
            if (gen != cancelGen.get() || snapshot == null) return;
            for (Waiter w : snapshot) {
                if (w.onFail != null) w.onFail.accept(msg);
            }
        });
    }

    private static void cleanupQuiet(String hash, long gen, Fi tmp) {
        try {
            if (tmp != null && tmp.exists() && gen == cancelGen.get()) tmp.delete();
        } catch (Exception ignored) {
        }
        if (gen == cancelGen.get()) {
            progress.remove(hash);
            running.remove(hash);
            futures.remove(hash);
            queued.remove(hash);
        }
    }

    /** 取消所有在途转码（世界切换 / 玩家关闭功能时调用） */
    public static void cancelAll() {
        cancelGen.incrementAndGet();
        for (Future<?> f : futures.values()) {
            try {
                if (f != null) f.cancel(true);
            } catch (Exception ignored) {
            }
        }
        for (Process p : running.values()) {
            try {
                if (p != null && p.isAlive()) p.destroyForcibly();
            } catch (Exception ignored) {
            }
        }
        futures.clear();
        running.clear();
        queued.clear();
        progress.clear();
    }

    private static void postFail(Consumer<String> onFail, String msg) {
        if (onFail != null) Core.app.post(() -> onFail.accept(msg));
    }
}
