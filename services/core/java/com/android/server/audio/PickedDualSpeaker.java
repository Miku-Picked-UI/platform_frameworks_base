/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.audio;

import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.ContentObserver;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.audiopolicy.AudioMix;
import android.media.audiopolicy.AudioMixingRule;
import android.media.audiopolicy.AudioPolicy;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Slog;

import java.util.ArrayList;
import java.util.List;

/**
 * Miku-Picked UI: Dual Speaker audio engine in system_server, next to AudioService.
 *
 * Routes media playback simultaneously to any two connected audio outputs (e.g. phone speaker +
 * Bluetooth, Bluetooth + USB, phone speaker + USB, A2DP + LE Audio, etc.) via a dynamic
 * ROUTE_FLAG_LOOP_BACK AudioPolicy and two preferred-device AudioTracks.
 *
 * AudioFlinger pins global session 0 effects (AxionFx) onto the REMOTE_SUBMIX master mix while
 * "picked_dual_speaker=1" is set, so AxionFx shapes the full signal once BEFORE the split:
 *   - Mode 0 (Stereo): Left -> Speaker A (L+L), Right -> Speaker B (R+R)
 *   - Mode 1 (Subwoofer + Mid-High): 4th-order Linkwitz-Riley (24 dB/oct) active crossover
 *       at configurable frequency (60..250 Hz); Mono LP -> Subwoofer, Stereo HP -> Mid-High
 *   - Swap roles, per-speaker gain (-18..+6 dB) with soft-clip safety limiter,
 *     and millisecond delay sync (-300..+300 ms).
 */
final class PickedDualSpeaker {

    private static final String TAG = "PickedDualSpeaker";

    static final String KEY_ENABLED = "picked_dual_speaker_enabled";
    static final String KEY_ACTIVE = "picked_dual_speaker_active";
    static final String KEY_MODE = "picked_dual_speaker_mode";
    static final String KEY_DEV_A = "picked_dual_speaker_dev_a";
    static final String KEY_DEV_B = "picked_dual_speaker_dev_b";
    static final String KEY_SWAP = "picked_dual_speaker_swap";
    static final String KEY_CROSSOVER_HZ = "picked_dual_speaker_crossover_hz";
    static final String KEY_GAIN_A = "picked_dual_speaker_gain_a";
    static final String KEY_GAIN_B = "picked_dual_speaker_gain_b";
    static final String KEY_DELAY_MS = "picked_dual_speaker_delay_ms";

    static final int MODE_STEREO = 0;
    static final int MODE_SUBWOOFER = 1;

    private static final int SAMPLE_RATE = 48000;
    private static final int BLOCK_FRAMES = 480; // 10 ms at 48 kHz
    private static final int MAX_DELAY_MS = 300;
    private static final int MAX_DELAY_FRAMES = (SAMPLE_RATE * MAX_DELAY_MS) / 1000;
    private static final int SILENCE_STANDBY_BLOCKS = 200; // ~2 seconds of silence

    private final Context mContext;
    private final AudioManager mAudioManager;
    private final Handler mHandler;
    private final Runnable mUpdate = this::update;

    private AudioPolicy mPolicy;
    private AudioMix mMix;
    private String mActiveRouteKey;
    private volatile boolean mRunning;
    private Thread mWorkerThread;

    // Live DSP parameters (read by audio thread without locking)
    private volatile int mMode = MODE_STEREO;
    private volatile boolean mSwap = false;
    private volatile int mCrossoverHz = 100;
    private volatile float mGainALin = 1.0f;
    private volatile float mGainBLin = 1.0f;
    private volatile int mDelayMs = 0;

    PickedDualSpeaker(Context context) {
        mContext = context;
        mAudioManager = context.getSystemService(AudioManager.class);
        final HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        mHandler = new Handler(thread.getLooper());
    }

    void start() {
        final ContentObserver observer = new ContentObserver(mHandler) {
            @Override
            public void onChange(boolean selfChange) {
                schedule();
            }
        };
        for (String key : new String[] {
                KEY_ENABLED, KEY_MODE, KEY_DEV_A, KEY_DEV_B,
                KEY_SWAP, KEY_CROSSOVER_HZ, KEY_GAIN_A, KEY_GAIN_B, KEY_DELAY_MS}) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(key), false, observer, UserHandle.USER_ALL);
        }

        final BroadcastReceiver userReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                schedule();
            }
        };
        mContext.registerReceiverAsUser(userReceiver, UserHandle.ALL,
                new IntentFilter(Intent.ACTION_USER_SWITCHED), null, mHandler);

        mAudioManager.registerAudioDeviceCallback(new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                schedule();
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                schedule();
            }
        }, mHandler);

        setActiveFlag(false);
        schedule();
    }

    private void schedule() {
        mHandler.removeCallbacks(mUpdate);
        mHandler.postDelayed(mUpdate, 250);
    }

    private String get(String key, int user) {
        return Settings.System.getStringForUser(mContext.getContentResolver(), key, user);
    }

    private int getInt(String key, int user, int def, int min, int max) {
        try {
            final String s = get(key, user);
            if (!TextUtils.isEmpty(s)) {
                return Math.max(min, Math.min(max, Integer.parseInt(s.trim())));
            }
        } catch (NumberFormatException ignored) {
        }
        return def;
    }

    private void setActiveFlag(boolean active) {
        try {
            Settings.System.putIntForUser(mContext.getContentResolver(),
                    KEY_ACTIVE, active ? 1 : 0, ActivityManager.getCurrentUser());
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot update active flag", e);
        }
    }

    static boolean isEligibleOutput(AudioDeviceInfo d) {
        if (!d.isSink()) return false;
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLE_SPEAKER:
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_LINE_DIGITAL:
            case AudioDeviceInfo.TYPE_AUX_LINE:
            case AudioDeviceInfo.TYPE_HDMI:
            case AudioDeviceInfo.TYPE_HDMI_ARC:
            case AudioDeviceInfo.TYPE_HDMI_EARC:
                return true;
            default:
                return false;
        }
    }

    static String deviceKey(AudioDeviceInfo d) {
        final String addr = d.getAddress();
        return d.getType() + ":" + (addr != null ? addr : "");
    }

    private List<AudioDeviceInfo> getEligibleOutputs() {
        final AudioDeviceInfo[] all = mAudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        final List<AudioDeviceInfo> out = new ArrayList<>();
        for (AudioDeviceInfo d : all) {
            if (isEligibleOutput(d)) {
                out.add(d);
            }
        }
        return out;
    }

    private AudioDeviceInfo findByKey(List<AudioDeviceInfo> list, String key) {
        if (TextUtils.isEmpty(key)) return null;
        for (AudioDeviceInfo d : list) {
            if (key.equals(deviceKey(d))) return d;
        }
        return null;
    }

    private void update() {
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = "1".equals(get(KEY_ENABLED, user));

        // Update live DSP parameters first (takes effect immediately without restart).
        mMode = getInt(KEY_MODE, user, MODE_STEREO, MODE_STEREO, MODE_SUBWOOFER);
        mSwap = "1".equals(get(KEY_SWAP, user));
        mCrossoverHz = getInt(KEY_CROSSOVER_HZ, user, 100, 60, 250);
        final int gainADb = getInt(KEY_GAIN_A, user, 0, -18, 6);
        final int gainBDb = getInt(KEY_GAIN_B, user, 0, -18, 6);
        mGainALin = (float) Math.pow(10.0, gainADb / 20.0);
        mGainBLin = (float) Math.pow(10.0, gainBDb / 20.0);
        mDelayMs = getInt(KEY_DELAY_MS, user, 0, -MAX_DELAY_MS, MAX_DELAY_MS);

        if (!enabled) {
            stopEngine();
            return;
        }

        final List<AudioDeviceInfo> outputs = getEligibleOutputs();
        if (outputs.size() < 2) {
            stopEngine();
            return;
        }

        final String wantKeyA = get(KEY_DEV_A, user);
        final String wantKeyB = get(KEY_DEV_B, user);

        AudioDeviceInfo devA = findByKey(outputs, wantKeyA);
        AudioDeviceInfo devB = findByKey(outputs, wantKeyB);

        // If user left a slot unset, auto-pick from available outputs.
        if (devA == null && TextUtils.isEmpty(wantKeyA)) {
            for (AudioDeviceInfo d : outputs) {
                if (devB == null || d.getId() != devB.getId()) {
                    devA = d;
                    break;
                }
            }
        }
        if (devB == null && TextUtils.isEmpty(wantKeyB)) {
            for (AudioDeviceInfo d : outputs) {
                if (devA == null || d.getId() != devA.getId()) {
                    devB = d;
                    break;
                }
            }
        }

        if (devA == null || devB == null || devA.getId() == devB.getId()) {
            stopEngine();
            return;
        }

        final String routeKey = devA.getId() + "|" + devB.getId();
        if (mRunning && routeKey.equals(mActiveRouteKey)) {
            return;
        }

        stopEngine();
        startEngine(devA, devB, routeKey);
    }

    private void startEngine(AudioDeviceInfo devA, AudioDeviceInfo devB, String routeKey) {
        try {
            final AudioFormat mixFormat = new AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build();

            final AudioMixingRule rule = new AudioMixingRule.Builder()
                    .addRule(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA).build(),
                            AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
                    .addRule(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_GAME).build(),
                            AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
                    .addRule(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_UNKNOWN).build(),
                            AudioMixingRule.RULE_MATCH_ATTRIBUTE_USAGE)
                    .excludeMixRule(AudioMixingRule.RULE_MATCH_UID, Process.SYSTEM_UID)
                    .build();

            final AudioMix mix = new AudioMix.Builder(rule)
                    .setFormat(mixFormat)
                    .setRouteFlags(AudioMix.ROUTE_FLAG_LOOP_BACK)
                    .build();

            final AudioPolicy policy = new AudioPolicy.Builder(mContext)
                    .addMix(mix)
                    .setLooper(mHandler.getLooper())
                    .build();

            if (mAudioManager.registerAudioPolicy(policy) != AudioManager.SUCCESS) {
                Slog.w(TAG, "registerAudioPolicy failed");
                return;
            }

            final AudioRecord record = policy.createAudioRecordSink(mix);
            if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                Slog.w(TAG, "createAudioRecordSink failed");
                if (record != null) record.release();
                mAudioManager.unregisterAudioPolicy(policy);
                return;
            }

            final AudioTrack trackA = createOutputTrack(devA);
            final AudioTrack trackB = createOutputTrack(devB);
            if (trackA == null || trackB == null) {
                if (trackA != null) trackA.release();
                if (trackB != null) trackB.release();
                record.release();
                mAudioManager.unregisterAudioPolicy(policy);
                return;
            }

            mPolicy = policy;
            mMix = mix;
            mActiveRouteKey = routeKey;
            mRunning = true;

            record.startRecording();
            // Pin global session 0 effects (AxionFx) to REMOTE_SUBMIX master mix before the split.
            mAudioManager.setParameters("picked_dual_speaker=1");
            setActiveFlag(true);

            final Thread worker = new Thread(() -> runDspLoop(record, trackA, trackB),
                    "PickedDualSpeakerDsp");
            mWorkerThread = worker;
            worker.start();

            Slog.i(TAG, "started dual speaker: A=" + devA.getProductName() + " (type "
                    + devA.getType() + "), B=" + devB.getProductName() + " (type "
                    + devB.getType() + ")");
        } catch (RuntimeException e) {
            Slog.e(TAG, "failed to start dual speaker engine", e);
            stopEngine();
        }
    }

    private AudioTrack createOutputTrack(AudioDeviceInfo device) {
        final int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
        final int bufBytes = Math.max(minBuf * 2, BLOCK_FRAMES * 4 * 6);
        final AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        final AudioFormat format = new AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build();
        final AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();
        if (track.getState() != AudioTrack.STATE_INITIALIZED) {
            Slog.w(TAG, "AudioTrack init failed for device type " + device.getType());
            track.release();
            return null;
        }
        track.setPreferredDevice(device);
        return track;
    }

    private void stopEngine() {
        final boolean wasRunning = mRunning || mPolicy != null;
        mRunning = false;
        mActiveRouteKey = null;

        final Thread worker = mWorkerThread;
        mWorkerThread = null;
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }

        if (mPolicy != null) {
            try {
                mAudioManager.unregisterAudioPolicy(mPolicy);
            } catch (RuntimeException e) {
                Slog.w(TAG, "unregisterAudioPolicy failed", e);
            }
            mPolicy = null;
            mMix = null;
        }

        if (wasRunning) {
            try {
                mAudioManager.setParameters("picked_dual_speaker=0");
            } catch (RuntimeException ignored) {
            }
            setActiveFlag(false);
            Slog.i(TAG, "stopped dual speaker");
        }
    }

    private void runDspLoop(AudioRecord record, AudioTrack trackA, AudioTrack trackB) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        final int blockShorts = BLOCK_FRAMES * 2;
        final short[] inBuf = new short[blockShorts];
        final short[] outBufA = new short[blockShorts];
        final short[] outBufB = new short[blockShorts];

        final DualDsp dsp = new DualDsp(SAMPLE_RATE);
        boolean tracksPlaying = false;
        int silentBlocks = 0;

        try {
            while (mRunning && !Thread.currentThread().isInterrupted()) {
                final int read = record.read(inBuf, 0, blockShorts, AudioRecord.READ_BLOCKING);
                if (read <= 0) {
                    if (read < 0) {
                        Slog.w(TAG, "AudioRecord.read error: " + read);
                        break;
                    }
                    continue;
                }

                // Detect silence so output tracks can enter standby when nothing is playing.
                boolean hasAudio = false;
                for (int i = 0; i < read; i++) {
                    if (inBuf[i] != 0) {
                        hasAudio = true;
                        break;
                    }
                }

                if (!hasAudio) {
                    silentBlocks++;
                    if (!tracksPlaying) {
                        continue;
                    }
                    if (silentBlocks >= SILENCE_STANDBY_BLOCKS) {
                        trackA.pause();
                        trackB.pause();
                        trackA.flush();
                        trackB.flush();
                        dsp.resetState();
                        tracksPlaying = false;
                        continue;
                    }
                } else {
                    silentBlocks = 0;
                    if (!tracksPlaying) {
                        // Ensure AudioFlinger global effects (AxionFx) are pinned to REMOTE_SUBMIX.
                        mAudioManager.setParameters("picked_dual_speaker=1");
                        trackA.play();
                        trackB.play();
                        tracksPlaying = true;
                    }
                }

                final int frames = read / 2;
                dsp.process(
                        inBuf, outBufA, outBufB, frames,
                        mMode, mSwap, mCrossoverHz,
                        mGainALin, mGainBLin, mDelayMs);

                // Non-blocking writes keep both speakers independent so a hiccup on one
                // output (e.g. Bluetooth) never stalls the other.
                trackA.write(outBufA, 0, frames * 2, AudioTrack.WRITE_NON_BLOCKING);
                trackB.write(outBufB, 0, frames * 2, AudioTrack.WRITE_NON_BLOCKING);
            }
        } catch (RuntimeException e) {
            Slog.e(TAG, "DSP loop error", e);
        } finally {
            try {
                record.stop();
            } catch (RuntimeException ignored) {
            }
            record.release();
            try {
                trackA.stop();
            } catch (RuntimeException ignored) {
            }
            trackA.release();
            try {
                trackB.stop();
            } catch (RuntimeException ignored) {
            }
            trackB.release();
        }
    }

    /**
     * Real-time stereo splitter, Linkwitz-Riley 4th-order (24 dB/oct) crossover,
     * per-speaker gain with soft-clip safety limiter, and delay-sync ring buffers.
     */
    private static final class DualDsp {
        private static final double INV_SHORT = 1.0 / 32768.0;
        private static final double SQRT1_2 = 0.7071067811865476;

        private final double mSampleRate;
        private int mLastCrossoverHz = -1;

        // LR4 = two cascaded 2nd-order Butterworth filters (in-phase, sums flat).
        private final Biquad mSubLp1 = new Biquad();
        private final Biquad mSubLp2 = new Biquad();
        private final Biquad mMidHpL1 = new Biquad();
        private final Biquad mMidHpL2 = new Biquad();
        private final Biquad mMidHpR1 = new Biquad();
        private final Biquad mMidHpR2 = new Biquad();

        // Circular stereo delay lines (interleaved L, R floats)
        private final int mDelayCap = MAX_DELAY_FRAMES + 1;
        private final float[] mDelayBufA = new float[(MAX_DELAY_FRAMES + 1) * 2];
        private final float[] mDelayBufB = new float[(MAX_DELAY_FRAMES + 1) * 2];
        private int mWriteIdx = 0;

        DualDsp(int sampleRate) {
            mSampleRate = sampleRate;
            updateCrossover(100);
        }

        void resetState() {
            mSubLp1.reset();
            mSubLp2.reset();
            mMidHpL1.reset();
            mMidHpL2.reset();
            mMidHpR1.reset();
            mMidHpR2.reset();
            java.util.Arrays.fill(mDelayBufA, 0f);
            java.util.Arrays.fill(mDelayBufB, 0f);
            mWriteIdx = 0;
        }

        private void updateCrossover(int fcHz) {
            if (fcHz == mLastCrossoverHz) return;
            mLastCrossoverHz = fcHz;
            final double fc = Math.max(40.0, Math.min(mSampleRate * 0.4, fcHz));
            mSubLp1.setLowPass(mSampleRate, fc, SQRT1_2);
            mSubLp2.setLowPass(mSampleRate, fc, SQRT1_2);
            mMidHpL1.setHighPass(mSampleRate, fc, SQRT1_2);
            mMidHpL2.setHighPass(mSampleRate, fc, SQRT1_2);
            mMidHpR1.setHighPass(mSampleRate, fc, SQRT1_2);
            mMidHpR2.setHighPass(mSampleRate, fc, SQRT1_2);
        }

        void process(short[] in, short[] outA, short[] outB, int frames,
                int mode, boolean swap, int crossoverHz,
                float gainA, float gainB, int delayMs) {
            if (mode == MODE_SUBWOOFER) {
                updateCrossover(crossoverHz);
            }

            final int delayFramesA = delayMs < 0
                    ? Math.min(MAX_DELAY_FRAMES, (int) ((-delayMs * mSampleRate) / 1000.0))
                    : 0;
            final int delayFramesB = delayMs > 0
                    ? Math.min(MAX_DELAY_FRAMES, (int) ((delayMs * mSampleRate) / 1000.0))
                    : 0;

            for (int f = 0; f < frames; f++) {
                final int idx = f * 2;
                final double inL = in[idx] * INV_SHORT;
                final double inR = in[idx + 1] * INV_SHORT;

                double p1L;
                double p1R;
                double p2L;
                double p2R;

                if (mode == MODE_SUBWOOFER) {
                    // Mono summed bass to Subwoofer; stereo mid-high to Mid-High speaker.
                    final double mono = 0.5 * (inL + inR);
                    final double sub = mSubLp2.process(mSubLp1.process(mono));
                    p1L = sub;
                    p1R = sub;
                    p2L = mMidHpL2.process(mMidHpL1.process(inL));
                    p2R = mMidHpR2.process(mMidHpR1.process(inR));
                } else {
                    // Stereo split: Left -> Speaker A (mono-to-stereo), Right -> Speaker B.
                    p1L = inL;
                    p1R = inL;
                    p2L = inR;
                    p2R = inR;
                }

                // Assign to Speaker A / Speaker B (respecting swap).
                final float sigAL = (float) (swap ? p2L : p1L);
                final float sigAR = (float) (swap ? p2R : p1R);
                final float sigBL = (float) (swap ? p1L : p2L);
                final float sigBR = (float) (swap ? p1R : p2R);

                // Write into circular delay lines.
                final int wPos = mWriteIdx * 2;
                mDelayBufA[wPos] = sigAL;
                mDelayBufA[wPos + 1] = sigAR;
                mDelayBufB[wPos] = sigBL;
                mDelayBufB[wPos + 1] = sigBR;

                int rIdxA = mWriteIdx - delayFramesA;
                if (rIdxA < 0) rIdxA += mDelayCap;
                int rIdxB = mWriteIdx - delayFramesB;
                if (rIdxB < 0) rIdxB += mDelayCap;

                final float dAL = mDelayBufA[rIdxA * 2] * gainA;
                final float dAR = mDelayBufA[rIdxA * 2 + 1] * gainA;
                final float dBL = mDelayBufB[rIdxB * 2] * gainB;
                final float dBR = mDelayBufB[rIdxB * 2 + 1] * gainB;

                outA[idx] = floatToShort(softClip(dAL));
                outA[idx + 1] = floatToShort(softClip(dAR));
                outB[idx] = floatToShort(softClip(dBL));
                outB[idx + 1] = floatToShort(softClip(dBR));

                mWriteIdx++;
                if (mWriteIdx >= mDelayCap) mWriteIdx = 0;
            }
        }

        private static double softClip(double x) {
            if (x > 0.95) {
                return 0.95 + 0.05 * Math.tanh((x - 0.95) / 0.05);
            } else if (x < -0.95) {
                return -0.95 - 0.05 * Math.tanh((-x - 0.95) / 0.05);
            }
            return x;
        }

        private static short floatToShort(double x) {
            final int v = (int) Math.round(x * 32767.0);
            if (v > 32767) return 32767;
            if (v < -32768) return -32768;
            return (short) v;
        }
    }

    /** Transposed Direct Form II biquad filter in double precision. */
    private static final class Biquad {
        private double b0 = 1.0, b1 = 0.0, b2 = 0.0;
        private double a1 = 0.0, a2 = 0.0;
        private double z1 = 0.0, z2 = 0.0;

        void reset() {
            z1 = 0.0;
            z2 = 0.0;
        }

        void setLowPass(double fs, double fc, double q) {
            final double w0 = 2.0 * Math.PI * fc / fs;
            final double cosW = Math.cos(w0);
            final double sinW = Math.sin(w0);
            final double alpha = sinW / (2.0 * q);
            final double a0 = 1.0 + alpha;
            b0 = ((1.0 - cosW) * 0.5) / a0;
            b1 = (1.0 - cosW) / a0;
            b2 = ((1.0 - cosW) * 0.5) / a0;
            a1 = (-2.0 * cosW) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        void setHighPass(double fs, double fc, double q) {
            final double w0 = 2.0 * Math.PI * fc / fs;
            final double cosW = Math.cos(w0);
            final double sinW = Math.sin(w0);
            final double alpha = sinW / (2.0 * q);
            final double a0 = 1.0 + alpha;
            b0 = ((1.0 + cosW) * 0.5) / a0;
            b1 = -(1.0 + cosW) / a0;
            b2 = ((1.0 + cosW) * 0.5) / a0;
            a1 = (-2.0 * cosW) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        double process(double x) {
            final double y = b0 * x + z1;
            z1 = b1 * x - a1 * y + z2;
            z2 = b2 * x - a2 * y;
            return y;
        }
    }
}
