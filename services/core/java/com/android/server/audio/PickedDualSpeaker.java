/*
 * SPDX-FileCopyrightText: 2026 Miku-Picked UI
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.server.audio;

import android.app.ActivityManager;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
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
import android.media.AudioSystem;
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
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;

/**
 * Miku-Picked UI: Dual Speaker audio engine in system_server, next to AudioService.
 *
 * Supports:
 *   1. Any two distinct Android audio outputs (e.g. phone speaker + Bluetooth, Bluetooth + USB,
 *      phone speaker + USB, Bluetooth A2DP + LE Audio, HDMI, etc.) via two preferred-device
 *      AudioTracks.
 *   2. Two Classic Bluetooth A2DP speakers simultaneously: sets Speaker A as primary A2DP and
 *      Speaker B as picked_dual_bt_secondary (observed by A2dpService -> dual SBC split encoder),
 *      packing Speaker A into the Left channel and Speaker B into the Right channel of a single
 *      Bluetooth A2DP AudioTrack.
 *
 * AudioFlinger pins global session 0 effects (AxionFx) onto the REMOTE_SUBMIX master mix while
 * "picked_dual_speaker=1" is set, so AxionFx shapes the full signal once BEFORE the split:
 *   - Mode 0 (Stereo): Left -> Speaker A, Right -> Speaker B
 *   - Mode 1 (Subwoofer + Mid-High): 4th-order Linkwitz-Riley (24 dB/oct) active crossover
 *       at configurable frequency (60..250 Hz); Mono LP -> Subwoofer, HP -> Mid-High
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
    static final String KEY_AUTO_DELAY = "picked_dual_speaker_auto_delay";
    static final String KEY_AUTO_DELAY_MS = "picked_dual_speaker_auto_delay_ms";
    static final String KEY_DUAL_BT_SECONDARY = "picked_dual_bt_secondary";
    static final String KEY_DUAL_BT_MIRROR = "picked_dual_bt_mirror";
    static final String KEY_BT_DELAYS = "picked_dual_bt_delays";
    static final String KEY_AXION_HEADROOM = "picked_dual_axion_headroom";

    static final String BT_A2DP_PREFIX = "bt_a2dp:";

    static final int MODE_STEREO = 0;
    static final int MODE_SUBWOOFER = 1;
    static final int MODE_MIRROR = 2;

    private static final int SAMPLE_RATE = 48000;
    private static final int BLOCK_FRAMES = 480; // 10 ms at 48 kHz
    private static final int MAX_DELAY_MS = 300;
    private static final int MAX_DELAY_FRAMES = (SAMPLE_RATE * MAX_DELAY_MS) / 1000;
    private static final int SILENCE_STANDBY_BLOCKS = 200; // ~2 seconds of silence

    private final Context mContext;
    private final AudioService mAudioService;
    private final AudioManager mAudioManager;
    private final BluetoothAdapter mBluetoothAdapter;
    private final Handler mHandler;
    private final Runnable mUpdate = this::update;

    private volatile BluetoothA2dp mA2dpProxy;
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
    private volatile int mManualDelayMs = 0;
    private volatile boolean mAutoDelay = false;
    private volatile int mAutoDelayMs = 0;
    private volatile boolean mAxionHeadroom = false;
    private volatile String mActiveTargetKeyA = "";
    private volatile String mActiveTargetKeyB = "";
    private volatile boolean mDualBtActive = false;
    private volatile AudioTrack mTrackA;
    private volatile AudioTrack mTrackB;
    private volatile int mInternalDeviceA = AudioSystem.DEVICE_NONE;
    private volatile int mInternalDeviceB = AudioSystem.DEVICE_NONE;

    PickedDualSpeaker(Context context, AudioService audioService) {
        mContext = context;
        mAudioService = audioService;
        mAudioManager = context.getSystemService(AudioManager.class);
        final BluetoothManager bm = context.getSystemService(BluetoothManager.class);
        mBluetoothAdapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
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
                KEY_SWAP, KEY_CROSSOVER_HZ, KEY_GAIN_A, KEY_GAIN_B,
                KEY_DELAY_MS, KEY_AUTO_DELAY, KEY_BT_DELAYS,
                KEY_AXION_HEADROOM}) {
            mContext.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor(key), false, observer, UserHandle.USER_ALL);
        }

        final BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.VOLUME_CHANGED_ACTION.equals(intent.getAction())) {
                    final int stream = intent.getIntExtra(AudioManager.EXTRA_VOLUME_STREAM_TYPE, -1);
                    if (stream == AudioManager.STREAM_MUSIC) {
                        syncMediaVolumeAcrossSpeakers();
                    }
                    return;
                }
                schedule();
            }
        };
        final IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_USER_SWITCHED);
        filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        filter.addAction(AudioManager.VOLUME_CHANGED_ACTION);
        mContext.registerReceiverAsUser(receiver, UserHandle.ALL, filter, null, mHandler);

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

        bindA2dpProxy();
        setActiveFlag(false);
        setDualBtSecondary("");
        schedule();
    }

    private void bindA2dpProxy() {
        if (mBluetoothAdapter == null) return;
        try {
            mBluetoothAdapter.getProfileProxy(mContext, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP && proxy instanceof BluetoothA2dp) {
                        mA2dpProxy = (BluetoothA2dp) proxy;
                        schedule();
                    }
                }

                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.A2DP) {
                        mA2dpProxy = null;
                        schedule();
                    }
                }
            }, BluetoothProfile.A2DP);
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot bind A2DP profile proxy", e);
        }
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

    private void setDualBtSecondary(String mac) {
        try {
            final String val = mac != null ? mac : "";
            final String cur = Settings.System.getString(
                    mContext.getContentResolver(), KEY_DUAL_BT_SECONDARY);
            if (!val.equals(cur != null ? cur : "")) {
                Settings.System.putString(
                        mContext.getContentResolver(), KEY_DUAL_BT_SECONDARY, val);
            }
        } catch (RuntimeException e) {
            Slog.w(TAG, "cannot update dual BT secondary", e);
        }
    }

    private void setDualBtMirror(boolean mirror) {
        try {
            final String val = mirror ? "1" : "0";
            final String cur = Settings.System.getString(
                    mContext.getContentResolver(), KEY_DUAL_BT_MIRROR);
            if (!val.equals(cur != null ? cur : "0")) {
                Settings.System.putString(
                        mContext.getContentResolver(), KEY_DUAL_BT_MIRROR, val);
            }
        } catch (RuntimeException ignored) {
        }
    }

    private static final class OutputTarget {
        final String key;
        final AudioDeviceInfo audioDevice;
        final BluetoothDevice btDevice;

        OutputTarget(String key, AudioDeviceInfo audioDevice, BluetoothDevice btDevice) {
            this.key = key;
            this.audioDevice = audioDevice;
            this.btDevice = btDevice;
        }

        boolean isBtA2dp() {
            return btDevice != null;
        }
    }

    static boolean isEligibleAudioDevice(AudioDeviceInfo d) {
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

    private AudioDeviceInfo findActiveA2dpAudioDevice() {
        for (AudioDeviceInfo d : mAudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (d.isSink() && d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                return d;
            }
        }
        return null;
    }

    private List<OutputTarget> getEligibleTargets() {
        final List<OutputTarget> out = new ArrayList<>();
        final BluetoothA2dp a2dp = mA2dpProxy;
        List<BluetoothDevice> btConnected = null;
        if (a2dp != null) {
            try {
                btConnected = a2dp.getConnectedDevices();
            } catch (RuntimeException ignored) {
            }
        }
        final boolean hasBtList = btConnected != null && !btConnected.isEmpty();

        if (hasBtList) {
            for (BluetoothDevice bt : btConnected) {
                if (bt != null && !TextUtils.isEmpty(bt.getAddress())) {
                    out.add(new OutputTarget(BT_A2DP_PREFIX + bt.getAddress(), null, bt));
                }
            }
        }

        for (AudioDeviceInfo d : mAudioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
            if (!isEligibleAudioDevice(d)) continue;
            if (hasBtList && d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) continue;
            out.add(new OutputTarget(deviceKey(d), d, null));
        }
        return out;
    }

    private OutputTarget findByKey(List<OutputTarget> list, String key) {
        if (TextUtils.isEmpty(key)) return null;
        for (OutputTarget t : list) {
            if (key.equals(t.key)) return t;
        }
        return null;
    }

    private void update() {
        final int user = ActivityManager.getCurrentUser();
        final boolean enabled = "1".equals(get(KEY_ENABLED, user));

        // Update live DSP parameters first (takes effect immediately without restart).
        mMode = getInt(KEY_MODE, user, MODE_STEREO, MODE_STEREO, MODE_MIRROR);
        mSwap = "1".equals(get(KEY_SWAP, user));
        mCrossoverHz = getInt(KEY_CROSSOVER_HZ, user, 100, 60, 250);
        final int gainADb = getInt(KEY_GAIN_A, user, 0, -18, 6);
        final int gainBDb = getInt(KEY_GAIN_B, user, 0, -18, 6);
        mGainALin = (float) Math.pow(10.0, gainADb / 20.0);
        mGainBLin = (float) Math.pow(10.0, gainBDb / 20.0);
        mManualDelayMs = getInt(KEY_DELAY_MS, user, 0, -MAX_DELAY_MS, MAX_DELAY_MS);
        mAutoDelay = "1".equals(get(KEY_AUTO_DELAY, user));
        mAxionHeadroom = "1".equals(get(KEY_AXION_HEADROOM, user));

        if (!enabled) {
            stopEngine();
            return;
        }

        final List<OutputTarget> targets = getEligibleTargets();
        if (targets.size() < 2) {
            stopEngine();
            return;
        }

        final String wantKeyA = get(KEY_DEV_A, user);
        final String wantKeyB = get(KEY_DEV_B, user);

        OutputTarget targetA = findByKey(targets, wantKeyA);
        OutputTarget targetB = findByKey(targets, wantKeyB);

        if (targetA == null && TextUtils.isEmpty(wantKeyA)) {
            for (OutputTarget t : targets) {
                if (targetB == null || !t.key.equals(targetB.key)) {
                    targetA = t;
                    break;
                }
            }
        }
        if (targetB == null && TextUtils.isEmpty(wantKeyB)) {
            for (OutputTarget t : targets) {
                if (targetA == null || !t.key.equals(targetA.key)) {
                    targetB = t;
                    break;
                }
            }
        }

        if (targetA == null || targetB == null || targetA.key.equals(targetB.key)) {
            stopEngine();
            return;
        }

        // Case 1: Two Classic Bluetooth A2DP speakers simultaneously!
        if (targetA.isBtA2dp() && targetB.isBtA2dp()) {
            if (mBluetoothAdapter != null) {
                try {
                    mBluetoothAdapter.setActiveDevice(
                            targetA.btDevice, BluetoothAdapter.ACTIVE_DEVICE_AUDIO);
                } catch (RuntimeException e) {
                    Slog.w(TAG, "setActiveDevice failed for primary BT speaker", e);
                }
            }
            setDualBtSecondary(targetB.btDevice.getAddress());
            setDualBtMirror(mMode == MODE_MIRROR);

            final AudioDeviceInfo a2dpDev = findActiveA2dpAudioDevice();
            if (a2dpDev == null) {
                // Wait for AudioDeviceCallback once Bluetooth A2DP sink appears.
                stopEngineKeepingDualBt();
                return;
            }
            final String routeKey = "dualbt:" + targetA.key + "|" + targetB.key
                    + ":" + a2dpDev.getId();
            mActiveTargetKeyA = targetA.key;
            mActiveTargetKeyB = targetB.key;
            mDualBtActive = true;
            if (mRunning && routeKey.equals(mActiveRouteKey)) {
                recomputeAutoDelay();
                return;
            }
            stopEngineKeepingDualBt();
            startEngine(a2dpDev, null, routeKey, true);
            recomputeAutoDelay();
            return;
        }

        // Case 2: Any two distinct Android audio outputs (e.g. Phone speaker + BT, BT + USB, etc.)
        setDualBtSecondary("");

        AudioDeviceInfo devA = resolveAudioDevice(targetA);
        AudioDeviceInfo devB = resolveAudioDevice(targetB);
        if (devA == null || devB == null || devA.getId() == devB.getId()) {
            stopEngine();
            return;
        }

        final String routeKey = devA.getId() + "|" + devB.getId();
        mActiveTargetKeyA = targetA.key;
        mActiveTargetKeyB = targetB.key;
        mDualBtActive = false;
        if (mRunning && routeKey.equals(mActiveRouteKey)) {
            recomputeAutoDelay();
            return;
        }

        stopEngine();
        startEngine(devA, devB, routeKey, false);
        recomputeAutoDelay();
    }

    private Map<String, Integer> parseBtDelays() {
        final Map<String, Integer> map = new HashMap<>();
        String raw = null;
        try {
            raw = Settings.System.getString(mContext.getContentResolver(), KEY_BT_DELAYS);
        } catch (RuntimeException ignored) {
        }
        if (TextUtils.isEmpty(raw)) return map;
        for (String entry : raw.split(";")) {
            final String[] kv = entry.split("=");
            if (kv.length != 2) continue;
            try {
                final int ms = Integer.parseInt(kv[1].trim());
                if (ms > 0) map.put(kv[0].trim().toUpperCase(Locale.ROOT), ms);
            } catch (NumberFormatException ignored) {
            }
        }
        return map;
    }

    private static int btDelayForKey(Map<String, Integer> btDelays, String key) {
        if (key == null || !key.startsWith(BT_A2DP_PREFIX)) return 0;
        final String mac = key.substring(BT_A2DP_PREFIX.length()).toUpperCase(Locale.ROOT);
        final Integer ms = btDelays.get(mac);
        return ms != null ? ms : 0;
    }

    private static int effectiveLatencyMs(String key, AudioTrack track,
            Map<String, Integer> btDelays) {
        int trackMs = 0;
        if (track != null) {
            try {
                trackMs = Math.max(0, track.getLatency());
            } catch (RuntimeException ignored) {
            }
        }
        final int btMs = btDelayForKey(btDelays, key);
        if (btMs > 0) {
            return Math.max(trackMs, btMs);
        }
        return trackMs;
    }

    private void recomputeAutoDelay() {
        final Map<String, Integer> btDelays = parseBtDelays();
        final int diff;
        if (mDualBtActive) {
            final int dA = btDelayForKey(btDelays, mActiveTargetKeyA);
            final int dB = btDelayForKey(btDelays, mActiveTargetKeyB);
            diff = dA - dB;
        } else {
            final int latA = effectiveLatencyMs(mActiveTargetKeyA, mTrackA, btDelays);
            final int latB = effectiveLatencyMs(mActiveTargetKeyB, mTrackB, btDelays);
            diff = latA - latB;
        }
        final int clamped = Math.max(-MAX_DELAY_MS, Math.min(MAX_DELAY_MS, diff));
        mAutoDelayMs = clamped;
        try {
            Settings.System.putIntForUser(mContext.getContentResolver(),
                    KEY_AUTO_DELAY_MS, clamped, ActivityManager.getCurrentUser());
        } catch (RuntimeException ignored) {
        }
    }

    private AudioDeviceInfo resolveAudioDevice(OutputTarget target) {
        if (!target.isBtA2dp()) {
            return target.audioDevice;
        }
        if (mBluetoothAdapter != null) {
            try {
                mBluetoothAdapter.setActiveDevice(
                        target.btDevice, BluetoothAdapter.ACTIVE_DEVICE_AUDIO);
            } catch (RuntimeException ignored) {
            }
        }
        return findActiveA2dpAudioDevice();
    }

    private void startEngine(AudioDeviceInfo devA, AudioDeviceInfo devB,
            String routeKey, boolean dualBtMode) {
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
            final AudioTrack trackB = dualBtMode ? null : createOutputTrack(devB);
            if (trackA == null || (!dualBtMode && trackB == null)) {
                if (trackA != null) trackA.release();
                if (trackB != null) trackB.release();
                record.release();
                mAudioManager.unregisterAudioPolicy(policy);
                return;
            }

            mPolicy = policy;
            mMix = mix;
            mActiveRouteKey = routeKey;
            mTrackA = trackA;
            mTrackB = trackB;
            mInternalDeviceA = devA != null
                    ? AudioDeviceInfo.convertDeviceTypeToInternalDevice(devA.getType())
                    : AudioSystem.DEVICE_NONE;
            mInternalDeviceB = devB != null
                    ? AudioDeviceInfo.convertDeviceTypeToInternalDevice(devB.getType())
                    : AudioSystem.DEVICE_NONE;
            mRunning = true;
            syncMediaVolumeAcrossSpeakers();

            record.startRecording();
            // Pin global session 0 effects (AxionFx) to REMOTE_SUBMIX master mix before the split.
            mAudioManager.setParameters("picked_dual_speaker=1");
            setActiveFlag(true);

            final Thread worker = new Thread(
                    () -> runDspLoop(record, trackA, trackB, dualBtMode),
                    "PickedDualSpeakerDsp");
            mWorkerThread = worker;
            worker.start();

            Slog.i(TAG, "started dual speaker (dualBt=" + dualBtMode + "): " + routeKey);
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

    private void syncMediaVolumeAcrossSpeakers() {
        if (!mRunning || mDualBtActive) return;
        final int vol = mAudioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
        final int devA = mInternalDeviceA;
        final int devB = mInternalDeviceB;
        if (devA != AudioSystem.DEVICE_NONE) {
            mAudioService.setPickedDualSpeakerDeviceVolume(devA, vol);
        }
        if (devB != AudioSystem.DEVICE_NONE) {
            mAudioService.setPickedDualSpeakerDeviceVolume(devB, vol);
        }
    }

    private void stopEngine() {
        setDualBtSecondary("");
        setDualBtMirror(false);
        stopEngineKeepingDualBt();
    }

    private void stopEngineKeepingDualBt() {
        final boolean wasRunning = mRunning || mPolicy != null;
        mRunning = false;
        mActiveRouteKey = null;
        mTrackA = null;
        mTrackB = null;
        mInternalDeviceA = AudioSystem.DEVICE_NONE;
        mInternalDeviceB = AudioSystem.DEVICE_NONE;

        // Unpin global session 0 effects (AxionFx) BEFORE closing REMOTE_SUBMIX so
        // AudioFlinger moves AxionFx back to the normal output cleanly without
        // disconnecting its effect handle (status=-7).
        if (wasRunning) {
            try {
                mAudioManager.setParameters("picked_dual_speaker=0");
            } catch (RuntimeException ignored) {
            }
        }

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
            setActiveFlag(false);
            Slog.i(TAG, "stopped dual speaker");
        }
    }

    private void runDspLoop(AudioRecord record, AudioTrack trackA, AudioTrack trackB,
            boolean dualBtMode) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        final int blockShorts = BLOCK_FRAMES * 2;
        final short[] inBuf = new short[blockShorts];
        final short[] outBufA = new short[blockShorts];
        final short[] outBufB = dualBtMode ? null : new short[blockShorts];

        final DualDsp dsp = new DualDsp(SAMPLE_RATE);
        final TrackWriter writerA = new TrackWriter(trackA, "PickedDualWriterA");
        final TrackWriter writerB = trackB != null
                ? new TrackWriter(trackB, "PickedDualWriterB")
                : null;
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
                        writerA.pauseAndFlush();
                        if (writerB != null) writerB.pauseAndFlush();
                        dsp.resetState();
                        tracksPlaying = false;
                        continue;
                    }
                } else {
                    silentBlocks = 0;
                    if (!tracksPlaying) {
                        mAudioManager.setParameters("picked_dual_speaker=1");
                        writerA.play();
                        if (writerB != null) writerB.play();
                        tracksPlaying = true;
                    }
                }

                final int frames = read / 2;
                final int samples = frames * 2;
                final int effDelayMs = Math.max(-MAX_DELAY_MS, Math.min(MAX_DELAY_MS,
                        (mAutoDelay ? mAutoDelayMs : 0) + mManualDelayMs));
                if (dualBtMode) {
                    dsp.processDualBt(
                            inBuf, outBufA, frames,
                            mMode, mSwap, mCrossoverHz,
                            mGainALin, mGainBLin, effDelayMs, mAxionHeadroom);
                    writerA.enqueue(outBufA, samples);
                } else {
                    dsp.process(
                            inBuf, outBufA, outBufB, frames,
                            mMode, mSwap, mCrossoverHz,
                            mGainALin, mGainBLin, effDelayMs, mAxionHeadroom);
                    writerA.enqueue(outBufA, samples);
                    if (writerB != null) writerB.enqueue(outBufB, samples);
                }
            }
        } catch (RuntimeException e) {
            Slog.e(TAG, "DSP loop error", e);
        } finally {
            try {
                record.stop();
            } catch (RuntimeException ignored) {
            }
            record.release();
            writerA.stopAndRelease();
            if (writerB != null) writerB.stopAndRelease();
        }
    }

    /**
     * Dedicated blocking AudioTrack writer thread so each output writes whole PCM blocks
     * cleanly without WRITE_NON_BLOCKING partial-write truncation or cross-speaker stalls.
     */
    private static final class TrackWriter {
        private final AudioTrack mTrack;
        private final ArrayBlockingQueue<short[]> mQueue = new ArrayBlockingQueue<>(10);
        private volatile boolean mActive = true;
        private final Thread mThread;

        TrackWriter(AudioTrack track, String name) {
            mTrack = track;
            mThread = new Thread(this::loop, name);
            mThread.start();
        }

        void play() {
            try {
                mTrack.play();
            } catch (RuntimeException ignored) {
            }
        }

        void pauseAndFlush() {
            mQueue.clear();
            try {
                mTrack.pause();
                mTrack.flush();
            } catch (RuntimeException ignored) {
            }
        }

        void enqueue(short[] src, int count) {
            final short[] copy = Arrays.copyOf(src, count);
            while (!mQueue.offer(copy)) {
                mQueue.poll();
            }
        }

        private void loop() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            while (mActive) {
                try {
                    final short[] block = mQueue.take();
                    int offset = 0;
                    while (offset < block.length && mActive) {
                        final int written = mTrack.write(
                                block, offset, block.length - offset, AudioTrack.WRITE_BLOCKING);
                        if (written <= 0) break;
                        offset += written;
                    }
                } catch (InterruptedException e) {
                    if (!mActive) break;
                } catch (RuntimeException e) {
                    Slog.w(TAG, "TrackWriter error", e);
                    break;
                }
            }
        }

        void stopAndRelease() {
            mActive = false;
            mQueue.clear();
            mThread.interrupt();
            try {
                mThread.join(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            try {
                mTrack.stop();
            } catch (RuntimeException ignored) {
            }
            mTrack.release();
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
                float gainA, float gainB, int delayMs, boolean axionHeadroom) {
            if (mode == MODE_SUBWOOFER) {
                updateCrossover(crossoverHz);
            }
            // Restore the -6 dB headroom applied by AxionFx's split-band limiter
            // so each crossover band plays at exact unity gain without clipping REMOTE_SUBMIX.
            final double makeup = (mode == MODE_SUBWOOFER && axionHeadroom) ? 2.0 : 1.0;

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
                    final double mono = 0.5 * (inL + inR);
                    final double sub = mSubLp2.process(mSubLp1.process(mono)) * makeup;
                    p1L = sub;
                    p1R = sub;
                    p2L = mMidHpL2.process(mMidHpL1.process(inL)) * makeup;
                    p2R = mMidHpR2.process(mMidHpR1.process(inR)) * makeup;
                } else if (mode == MODE_MIRROR) {
                    // Dual Stereo: full stereo (L, R) on both speakers/earbuds.
                    p1L = inL;
                    p1R = inR;
                    p2L = inL;
                    p2R = inR;
                } else {
                    p1L = inL;
                    p1R = inL;
                    p2L = inR;
                    p2R = inR;
                }

                final float sigAL = (float) (swap ? p2L : p1L);
                final float sigAR = (float) (swap ? p2R : p1R);
                final float sigBL = (float) (swap ? p1L : p2L);
                final float sigBR = (float) (swap ? p1R : p2R);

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

        /**
         * Packs Speaker A into the Left channel and Speaker B into the Right channel
         * of a single stereo buffer for the Bluetooth dual-SBC split encoder.
         */
        void processDualBt(short[] in, short[] outPacked, int frames,
                int mode, boolean swap, int crossoverHz,
                float gainA, float gainB, int delayMs, boolean axionHeadroom) {
            if (mode == MODE_MIRROR) {
                // Full stereo pass-through; Bluetooth SBC encoder clones the full-stereo
                // packet to both connected earbuds/speakers.
                for (int f = 0; f < frames; f++) {
                    final int idx = f * 2;
                    outPacked[idx] = floatToShort(softClip(in[idx] * INV_SHORT * gainA));
                    outPacked[idx + 1] = floatToShort(softClip(in[idx + 1] * INV_SHORT * gainA));
                }
                return;
            }
            if (mode == MODE_SUBWOOFER) {
                updateCrossover(crossoverHz);
            }
            final double makeup = (mode == MODE_SUBWOOFER && axionHeadroom) ? 2.0 : 1.0;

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

                double p1;
                double p2;
                if (mode == MODE_SUBWOOFER) {
                    final double mono = 0.5 * (inL + inR);
                    p1 = mSubLp2.process(mSubLp1.process(mono)) * makeup;
                    final double hpL = mMidHpL2.process(mMidHpL1.process(inL));
                    final double hpR = mMidHpR2.process(mMidHpR1.process(inR));
                    p2 = 0.5 * (hpL + hpR) * makeup;
                } else {
                    p1 = inL;
                    p2 = inR;
                }

                final float sigA = (float) (swap ? p2 : p1);
                final float sigB = (float) (swap ? p1 : p2);

                final int wPos = mWriteIdx * 2;
                mDelayBufA[wPos] = sigA;
                mDelayBufB[wPos] = sigB;

                int rIdxA = mWriteIdx - delayFramesA;
                if (rIdxA < 0) rIdxA += mDelayCap;
                int rIdxB = mWriteIdx - delayFramesB;
                if (rIdxB < 0) rIdxB += mDelayCap;

                outPacked[idx] = floatToShort(softClip(mDelayBufA[rIdxA * 2] * gainA));
                outPacked[idx + 1] = floatToShort(softClip(mDelayBufB[rIdxB * 2] * gainB));

                mWriteIdx++;
                if (mWriteIdx >= mDelayCap) mWriteIdx = 0;
            }
        }

        private static double softClip(double x) {
            if (x > 0.88) {
                return 0.88 + 0.11 * Math.tanh((x - 0.88) / 0.11);
            } else if (x < -0.88) {
                return -0.88 - 0.11 * Math.tanh((-x - 0.88) / 0.11);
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
