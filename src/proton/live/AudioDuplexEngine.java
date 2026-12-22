package proton.live;

import proton.live.LiveContracts.AudioListener;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import java.util.Arrays;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Full-duplex PCM audio engine using pure {@code javax.sound.sampled}:
 * <ul>
 *     <li>Mic capture: 16 kHz, 16-bit signed little-endian mono in 40 ms chunks (1280 B)</li>
 *     <li>Speaker playback: 24 kHz, 16-bit signed little-endian mono with tight 4800 B (100 ms) buffer</li>
 *     <li>Echo gate while speaking (250 ms hold) + 2-chunk consecutive barge-in flush</li>
 * </ul>
 */
public final class AudioDuplexEngine {

    private static final float MIC_SAMPLE_RATE = 16000.0f;
    private static final float SPEAKER_SAMPLE_RATE = 24000.0f;
    private static final int SAMPLE_BITS = 16;
    private static final int CHANNELS = 1;
    private static final boolean SIGNED = true;
    private static final boolean BIG_ENDIAN = false;

    private static final AudioFormat MIC_FORMAT =
            new AudioFormat(MIC_SAMPLE_RATE, SAMPLE_BITS, CHANNELS, SIGNED, BIG_ENDIAN);
    private static final AudioFormat SPEAKER_FORMAT =
            new AudioFormat(SPEAKER_SAMPLE_RATE, SAMPLE_BITS, CHANNELS, SIGNED, BIG_ENDIAN);

    /** 40 ms at 16 kHz, 16-bit mono = 1280 bytes (640 samples). */
    private static final int MIC_CHUNK_BYTES = 1280;
    /** 320 ms ring buffer on TargetDataLine to prevent overrun under GC/UI jitter. */
    private static final int MIC_LINE_BUFFER_BYTES = MIC_CHUNK_BYTES * 8;

    /** 100 ms at 24 kHz, 16-bit mono = 4800 bytes. */
    private static final int SPEAKER_LINE_BUFFER_BYTES = 4800;
    /** 20 ms write slice so flushPlayback() interrupts quickly without blocking. */
    private static final int PLAYBACK_SLICE_BYTES = 960;

    /** Playback active window for echo suppression after the most recent speaker write. */
    private static final long SPEAKING_HOLD_MS = 250L;
    /** Normalized RMS threshold (0..1) to suppress speaker echo and detect direct user speech. */
    private static final float BARGE_IN_RMS_THRESHOLD = 0.060f;
    /** Number of consecutive 40 ms chunks above threshold required for instant local barge-in. */
    private static final int BARGE_IN_CONSECUTIVE_CHUNKS = 2;

    private static final long THREAD_JOIN_TIMEOUT_MS = 1500L;

    private static final class PlaybackPacket {
        final long epoch;
        final byte[] pcm;

        PlaybackPacket(long epoch, byte[] pcm) {
            this.epoch = epoch;
            this.pcm = pcm;
        }
    }

    private final Object lifecycleLock = new Object();
    private final Object queueLock = new Object();
    private final Object speakerControlLock = new Object();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final AtomicLong playbackEpoch = new AtomicLong(0L);
    private final AtomicLong lastPlaybackWriteMs = new AtomicLong(0L);
    private final BlockingQueue<PlaybackPacket> playbackQueue = new LinkedBlockingQueue<>();

    private volatile AudioListener listener;
    private volatile TargetDataLine micLine;
    private volatile SourceDataLine speakerLine;
    private Thread micThread;
    private Thread playbackThread;

    public AudioDuplexEngine() {
    }

    /**
     * Starts full-duplex mic capture and speaker playback.
     * Missing or headless audio devices are handled gracefully without throwing.
     */
    public void start(AudioListener listener) {
        synchronized (lifecycleLock) {
            stop();
            this.listener = listener;
            synchronized (queueLock) {
                this.playbackEpoch.incrementAndGet();
                this.playbackQueue.clear();
                this.lastPlaybackWriteMs.set(0L);
            }

            TargetDataLine openedMic = openMicLineQuietly();
            SourceDataLine openedSpeaker = openSpeakerLineQuietly();

            this.micLine = openedMic;
            this.speakerLine = openedSpeaker;
            this.running.set(true);

            if (openedSpeaker != null) {
                Thread spk = new Thread(this::playbackLoop, "Proton-AudioSpeaker");
                spk.setDaemon(true);
                this.playbackThread = spk;
                spk.start();
            }

            if (openedMic != null) {
                Thread mic = new Thread(this::micLoop, "Proton-AudioMic");
                mic.setDaemon(true);
                this.micThread = mic;
                mic.start();
            }
        }
    }

    /**
     * Stops capture and playback, closes both audio lines, and joins worker threads cleanly.
     */
    public void stop() {
        synchronized (lifecycleLock) {
            synchronized (queueLock) {
                running.set(false);
                playbackEpoch.incrementAndGet();
                playbackQueue.clear();
                lastPlaybackWriteMs.set(0L);
            }

            TargetDataLine mic = this.micLine;
            this.micLine = null;
            if (mic != null) {
                try {
                    mic.stop();
                } catch (Exception ignored) {
                }
                try {
                    mic.flush();
                } catch (Exception ignored) {
                }
                try {
                    mic.close();
                } catch (Exception ignored) {
                }
            }

            synchronized (speakerControlLock) {
                SourceDataLine spk = this.speakerLine;
                if (spk != null) {
                    try {
                        spk.stop();
                    } catch (Exception ignored) {
                    }
                    try {
                        spk.flush();
                    } catch (Exception ignored) {
                    }
                }
            }

            Thread mThread = this.micThread;
            this.micThread = null;
            if (mThread != null && mThread != Thread.currentThread()) {
                mThread.interrupt();
                try {
                    mThread.join(THREAD_JOIN_TIMEOUT_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            Thread pThread = this.playbackThread;
            this.playbackThread = null;
            if (pThread != null && pThread != Thread.currentThread()) {
                pThread.interrupt();
                try {
                    pThread.join(THREAD_JOIN_TIMEOUT_MS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }

            synchronized (speakerControlLock) {
                SourceDataLine spk = this.speakerLine;
                this.speakerLine = null;
                if (spk != null) {
                    try {
                        spk.close();
                    } catch (Exception ignored) {
                    }
                }
            }

            this.listener = null;
        }
    }

    public void setMuted(boolean muted) {
        this.muted.set(muted);
    }

    public boolean isMuted() {
        return muted.get();
    }

    /**
     * Enqueues 24 kHz 16-bit signed little-endian mono PCM for immediate playback.
     */
    public void playPcm24k(byte[] pcm) {
        if (!running.get() || pcm == null || pcm.length < 2) {
            return;
        }
        SourceDataLine spk = this.speakerLine;
        if (spk == null) {
            return;
        }
        int alignedLen = pcm.length & ~1;
        if (alignedLen <= 0) {
            return;
        }
        byte[] copy = Arrays.copyOf(pcm, alignedLen);
        synchronized (queueLock) {
            if (!running.get() || this.speakerLine == null) {
                return;
            }
            long epoch = playbackEpoch.get();
            lastPlaybackWriteMs.set(System.currentTimeMillis());
            playbackQueue.offer(new PlaybackPacket(epoch, copy));
        }
    }

    /**
     * Immediately drops queued playback audio and flushes the hardware output buffer.
     */
    public void flushPlayback() {
        synchronized (queueLock) {
            playbackEpoch.incrementAndGet();
            playbackQueue.clear();
            lastPlaybackWriteMs.set(0L);
        }
        synchronized (speakerControlLock) {
            SourceDataLine spk = this.speakerLine;
            if (spk != null && spk.isOpen()) {
                try {
                    spk.stop();
                } catch (Exception ignored) {
                }
                try {
                    spk.flush();
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * Returns {@code true} while speaker playback wrote within the last 250 ms.
     */
    public boolean isSpeaking() {
        long last = lastPlaybackWriteMs.get();
        if (last <= 0L) {
            return false;
        }
        return (System.currentTimeMillis() - last) <= SPEAKING_HOLD_MS;
    }

    private void micLoop() {
        byte[] chunkBuf = new byte[MIC_CHUNK_BYTES];
        int bargeInStreak = 0;
        byte[] pendingBargeInChunk = null;
        float pendingBargeInRms = 0.0f;

        while (running.get()) {
            TargetDataLine mic = this.micLine;
            if (mic == null || !mic.isOpen()) {
                break;
            }

            int totalRead = 0;
            while (totalRead < MIC_CHUNK_BYTES && running.get()) {
                int n;
                try {
                    n = mic.read(chunkBuf, totalRead, MIC_CHUNK_BYTES - totalRead);
                } catch (Exception e) {
                    n = -1;
                }
                if (n <= 0) {
                    break;
                }
                totalRead += n;
            }

            if (!running.get()) {
                break;
            }
            if (totalRead < MIC_CHUNK_BYTES) {
                if (!mic.isOpen()) {
                    break;
                }
                try {
                    Thread.sleep(20L);
                } catch (InterruptedException e) {
                    if (!running.get()) {
                        break;
                    }
                }
                continue;
            }

            float rms = computeNormalizedRms(chunkBuf, totalRead);

            if (muted.get()) {
                bargeInStreak = 0;
                pendingBargeInChunk = null;
                continue;
            }

            if (isSpeaking()) {
                if (rms >= BARGE_IN_RMS_THRESHOLD) {
                    bargeInStreak++;
                    if (bargeInStreak == 1) {
                        pendingBargeInChunk = Arrays.copyOf(chunkBuf, totalRead);
                        pendingBargeInRms = rms;
                    } else if (bargeInStreak >= BARGE_IN_CONSECUTIVE_CHUNKS) {
                        bargeInStreak = 0;
                        byte[] firstChunk = pendingBargeInChunk;
                        float firstRms = pendingBargeInRms;
                        pendingBargeInChunk = null;

                        flushPlayback();
                        AudioListener l = this.listener;
                        if (l != null) {
                            try {
                                l.onLocalBargeIn();
                            } catch (Exception ignored) {
                            }
                            if (firstChunk != null) {
                                try {
                                    l.onMicPcmChunk(firstChunk, firstRms);
                                } catch (Exception ignored) {
                                }
                            }
                            byte[] currentChunk = Arrays.copyOf(chunkBuf, totalRead);
                            try {
                                l.onMicPcmChunk(currentChunk, rms);
                            } catch (Exception ignored) {
                            }
                        }
                    }
                } else {
                    bargeInStreak = 0;
                    pendingBargeInChunk = null;
                }
            } else {
                bargeInStreak = 0;
                pendingBargeInChunk = null;
                AudioListener l = this.listener;
                if (l != null) {
                    byte[] out = Arrays.copyOf(chunkBuf, totalRead);
                    try {
                        l.onMicPcmChunk(out, rms);
                    } catch (Exception ignored) {
                    }
                }
            }
        }
    }

    private void playbackLoop() {
        while (running.get()) {
            PlaybackPacket pkt;
            try {
                pkt = playbackQueue.poll(100L, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                if (!running.get()) {
                    break;
                }
                continue;
            }
            if (pkt == null || !running.get() || pkt.epoch != playbackEpoch.get()) {
                continue;
            }

            SourceDataLine spk = this.speakerLine;
            if (spk == null || !spk.isOpen()) {
                break;
            }

            synchronized (speakerControlLock) {
                if (!running.get() || pkt.epoch != playbackEpoch.get()) {
                    continue;
                }
                if (!spk.isRunning()) {
                    try {
                        spk.flush();
                        spk.start();
                    } catch (Exception ignored) {
                        continue;
                    }
                }
            }

            byte[] data = pkt.pcm;
            int offset = 0;
            while (offset < data.length && running.get() && pkt.epoch == playbackEpoch.get()) {
                int remaining = data.length - offset;
                int slice = Math.min(PLAYBACK_SLICE_BYTES, remaining) & ~1;
                if (slice <= 0) {
                    break;
                }
                int written;
                try {
                    written = spk.write(data, offset, slice);
                } catch (Exception e) {
                    break;
                }
                if (written <= 0) {
                    break;
                }
                synchronized (queueLock) {
                    if (running.get() && pkt.epoch == playbackEpoch.get()) {
                        lastPlaybackWriteMs.set(System.currentTimeMillis());
                    }
                }
                offset += written;
            }
        }
    }

    private static TargetDataLine openMicLineQuietly() {
        DataLine.Info info = new DataLine.Info(TargetDataLine.class, MIC_FORMAT);
        TargetDataLine candidate = null;
        try {
            if (!AudioSystem.isLineSupported(info)) {
                return null;
            }
            candidate = (TargetDataLine) AudioSystem.getLine(info);
            try {
                candidate.open(MIC_FORMAT, MIC_LINE_BUFFER_BYTES);
            } catch (IllegalArgumentException ex) {
                candidate.open(MIC_FORMAT);
            }
            candidate.start();
            return candidate;
        } catch (Exception | LinkageError e) {
            if (candidate != null) {
                try {
                    candidate.close();
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    private static SourceDataLine openSpeakerLineQuietly() {
        DataLine.Info info = new DataLine.Info(SourceDataLine.class, SPEAKER_FORMAT);
        SourceDataLine candidate = null;
        try {
            if (!AudioSystem.isLineSupported(info)) {
                return null;
            }
            candidate = (SourceDataLine) AudioSystem.getLine(info);
            try {
                candidate.open(SPEAKER_FORMAT, SPEAKER_LINE_BUFFER_BYTES);
            } catch (IllegalArgumentException ex) {
                candidate.open(SPEAKER_FORMAT);
            }
            candidate.start();
            return candidate;
        } catch (Exception | LinkageError e) {
            if (candidate != null) {
                try {
                    candidate.close();
                } catch (Exception ignored) {
                }
            }
            return null;
        }
    }

    private static float computeNormalizedRms(byte[] pcm, int length) {
        int samples = length / 2;
        if (samples <= 0) {
            return 0.0f;
        }
        double sumSq = 0.0;
        for (int i = 0; i + 1 < length; i += 2) {
            short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            double norm = sample / 32768.0;
            sumSq += norm * norm;
        }
        float rms = (float) Math.sqrt(sumSq / samples);
        if (rms < 0.0f) {
            return 0.0f;
        }
        return Math.min(1.0f, rms);
    }
}
