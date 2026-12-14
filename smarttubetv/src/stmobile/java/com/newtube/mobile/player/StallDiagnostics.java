package com.newtube.mobile.player;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Format;
import androidx.media3.common.Player;
import androidx.media3.common.Tracks;
import androidx.media3.exoplayer.DecoderCounters;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.analytics.AnalyticsListener;
import androidx.media3.exoplayer.source.LoadEventInfo;
import androidx.media3.exoplayer.source.MediaLoadData;

import com.liskovsoft.smartyoutubetv2.common.misc.NetPath;

import java.io.IOException;
import java.util.function.Supplier;

/**
 * NEWTUBE(diag-stuck-loading): the player-side half of the stuck-loading probes (the selector
 * half is {@link ProbedTrackSelector}). Every event that could repeat in a loop goes through
 * {@link LoopProbe}, so it costs a few lines per second at most; while the player is BUFFERING a
 * {@code stall-watch} line every {@link #WATCH_INTERVAL_MS} reports position, buffer, loading
 * state and the formats actually fed to the renderers, and flushes the muted probe counters.
 * Callbacks run on the main thread.
 */
final class StallDiagnostics implements AnalyticsListener {
    static final long WATCH_INTERVAL_MS = 3_000;

    private final Supplier<ExoPlayer> mPlayer;
    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final Runnable mWatch = this::watch;
    private long mBufferingSinceMs = -1;
    /** Stack dumps already written for the current BUFFERING stretch (at 6 s, then 30 s). */
    private int mStackDumps;
    static final long[] STACK_DUMP_AT_MS = {6_000, 30_000};

    StallDiagnostics(Supplier<ExoPlayer> player) {
        mPlayer = player;
    }

    void release() {
        mHandler.removeCallbacks(mWatch);
        mBufferingSinceMs = -1;
    }

    @Override
    public void onPlaybackStateChanged(EventTime eventTime, int state) {
        LoopProbe.hit("player-state", stateName(state) + " +" + NetPath.elapsedMs()
                + " pos=" + eventTime.currentPlaybackPositionMs
                + " totalBufMs=" + eventTime.totalBufferedDurationMs);
        mHandler.removeCallbacks(mWatch);
        if (state == Player.STATE_BUFFERING) {
            mBufferingSinceMs = SystemClock.elapsedRealtime();
            mStackDumps = 0;
            mHandler.postDelayed(mWatch, WATCH_INTERVAL_MS);
        } else {
            mBufferingSinceMs = -1;
        }
    }

    private void watch() {
        ExoPlayer player = mPlayer.get();
        if (player == null || player.getPlaybackState() != Player.STATE_BUFFERING
                || mBufferingSinceMs < 0) {
            return;
        }
        NetPath.log(NetPath.context() + " stall-watch bufferingMs="
                + (SystemClock.elapsedRealtime() - mBufferingSinceMs)
                + " pos=" + player.getCurrentPosition()
                + " bufferedPos=" + player.getBufferedPosition()
                + " totalBufMs=" + player.getTotalBufferedDuration()
                + " loading=" + yn(player.isLoading())
                + " pwr=" + yn(player.getPlayWhenReady())
                + " suppress=" + player.getPlaybackSuppressionReason()
                + " items=" + player.getMediaItemCount()
                + " v" + formatTag(player.getVideoFormat()).trim()
                + " a" + formatTag(player.getAudioFormat()).trim()
                + " selected=" + selectedTag(player.getCurrentTracks())
                + " error=" + (player.getPlayerError() != null
                        ? player.getPlayerError().getErrorCodeName() : "none"));
        LoopProbe.flush();
        long bufferingMs = SystemClock.elapsedRealtime() - mBufferingSinceMs;
        if (mStackDumps < STACK_DUMP_AT_MS.length && bufferingMs >= STACK_DUMP_AT_MS[mStackDumps]) {
            mStackDumps++;
            dumpPlayerThreads(bufferingMs);
        }
        mHandler.postDelayed(mWatch, WATCH_INTERVAL_MS);
    }

    /**
     * Where every loader, playback and Cronet thread is right now: a track whose load never ends
     * shows up as a loader thread parked in the call that does not return.
     */
    static void dumpPlayerThreads(long bufferingMs) {
        String context = NetPath.context();
        int dumped = 0;
        for (java.util.Map.Entry<Thread, StackTraceElement[]> entry
                : Thread.getAllStackTraces().entrySet()) {
            Thread thread = entry.getKey();
            String name = thread.getName();
            if (!name.contains("ExoPlayer") && !name.contains("Loader")
                    && !name.contains("Cronet") && !name.startsWith("OkHttp")) {
                continue;
            }
            StringBuilder frames = new StringBuilder();
            StackTraceElement[] stack = entry.getValue();
            for (int i = 0; i < stack.length && i < 14; i++) {
                String cls = stack[i].getClassName();
                if (i > 0) {
                    frames.append(" < ");
                }
                frames.append(cls.substring(cls.lastIndexOf('.') + 1)).append('.')
                        .append(stack[i].getMethodName()).append(':').append(stack[i].getLineNumber());
            }
            NetPath.log(context + " stall-stack bufferingMs=" + bufferingMs + " thread=" + name
                    + " state=" + thread.getState() + " at " + frames);
            dumped++;
        }
        NetPath.log(context + " stall-stack bufferingMs=" + bufferingMs + " threads=" + dumped);
    }

    @Override
    public void onIsLoadingChanged(EventTime eventTime, boolean isLoading) {
        LoopProbe.hit("is-loading", yn(isLoading) + " totalBufMs=" + eventTime.totalBufferedDurationMs);
    }

    @Override
    public void onPlayWhenReadyChanged(EventTime eventTime, boolean playWhenReady, int reason) {
        LoopProbe.hit("play-when-ready", yn(playWhenReady) + " reason=" + reason);
    }

    @Override
    public void onPlaybackSuppressionReasonChanged(EventTime eventTime, int reason) {
        LoopProbe.hit("suppression", "reason=" + reason);
    }

    @Override
    public void onPositionDiscontinuity(EventTime eventTime, Player.PositionInfo oldPosition,
            Player.PositionInfo newPosition, int reason) {
        LoopProbe.hit("discontinuity", "reason=" + reason + " " + oldPosition.positionMs
                + "->" + newPosition.positionMs);
    }

    @Override
    public void onTimelineChanged(EventTime eventTime, int reason) {
        LoopProbe.hit("timeline-changed", "reason=" + reason
                + " windows=" + eventTime.timeline.getWindowCount());
    }

    @Override
    public void onTracksChanged(EventTime eventTime, Tracks tracks) {
        LoopProbe.hit("tracks-changed", "groups=" + tracks.getGroups().size()
                + " selected=" + selectedTag(tracks));
    }

    @Override
    public void onRendererReadyChanged(EventTime eventTime, int rendererIndex, int rendererTrackType,
            boolean isRendererReady) {
        LoopProbe.hit("renderer-ready-" + trackName(rendererTrackType),
                "index=" + rendererIndex + " ready=" + yn(isRendererReady));
    }

    @Override
    public void onDownstreamFormatChanged(EventTime eventTime, MediaLoadData mediaLoadData) {
        LoopProbe.hit("downstream-format-" + trackName(mediaLoadData.trackType),
                formatTag(mediaLoadData.trackFormat));
    }

    @Override
    public void onLoadStarted(EventTime eventTime, LoadEventInfo loadEventInfo,
            MediaLoadData mediaLoadData, int retryCount) {
        LoopProbe.hit("load-start-" + trackName(mediaLoadData.trackType),
                loadTag(mediaLoadData) + " retry=" + retryCount);
    }

    @Override
    public void onLoadCompleted(EventTime eventTime, LoadEventInfo loadEventInfo,
            MediaLoadData mediaLoadData) {
        LoopProbe.hit("load-done-" + trackName(mediaLoadData.trackType), loadTag(mediaLoadData)
                + " loadMs=" + loadEventInfo.loadDurationMs + " bytes=" + loadEventInfo.bytesLoaded);
    }

    @Override
    public void onLoadCanceled(EventTime eventTime, LoadEventInfo loadEventInfo,
            MediaLoadData mediaLoadData) {
        LoopProbe.hit("load-cancel-" + trackName(mediaLoadData.trackType), loadTag(mediaLoadData)
                + " loadMs=" + loadEventInfo.loadDurationMs + " bytes=" + loadEventInfo.bytesLoaded);
    }

    @Override
    public void onLoadError(EventTime eventTime, LoadEventInfo loadEventInfo,
            MediaLoadData mediaLoadData, IOException error, boolean wasCanceled) {
        LoopProbe.hit("load-error-" + trackName(mediaLoadData.trackType), loadTag(mediaLoadData)
                + " canceled=" + yn(wasCanceled) + " error=" + NetPath.throwableSummary(error));
    }

    @Override
    public void onAudioEnabled(EventTime eventTime, DecoderCounters decoderCounters) {
        LoopProbe.hit("renderer-enabled-audio", null);
    }

    @Override
    public void onAudioDisabled(EventTime eventTime, DecoderCounters decoderCounters) {
        LoopProbe.hit("renderer-disabled-audio", null);
    }

    @Override
    public void onVideoEnabled(EventTime eventTime, DecoderCounters decoderCounters) {
        LoopProbe.hit("renderer-enabled-video", null);
    }

    @Override
    public void onVideoDisabled(EventTime eventTime, DecoderCounters decoderCounters) {
        LoopProbe.hit("renderer-disabled-video", null);
    }

    @Override
    public void onAudioSinkError(EventTime eventTime, Exception audioSinkError) {
        LoopProbe.hit("audio-sink-error", NetPath.throwableSummary(audioSinkError));
    }

    @Override
    public void onAudioCodecError(EventTime eventTime, Exception audioCodecError) {
        LoopProbe.hit("audio-codec-error", NetPath.throwableSummary(audioCodecError));
    }

    @Override
    public void onVideoCodecError(EventTime eventTime, Exception videoCodecError) {
        LoopProbe.hit("video-codec-error", NetPath.throwableSummary(videoCodecError));
    }

    private static String loadTag(MediaLoadData data) {
        return "data=" + data.dataType + formatTag(data.trackFormat)
                + " startMs=" + data.mediaStartTimeMs + " endMs=" + data.mediaEndTimeMs;
    }

    private static String selectedTag(Tracks tracks) {
        StringBuilder out = new StringBuilder("[");
        for (Tracks.Group group : tracks.getGroups()) {
            for (int i = 0; i < group.length; i++) {
                if (group.isTrackSelected(i)) {
                    if (out.length() > 1) {
                        out.append(',');
                    }
                    out.append(trackName(group.getType())).append(':')
                            .append(group.getTrackFormat(i).id)
                            .append(group.isTrackSupported(i) ? "" : "(unsupported)");
                }
            }
        }
        return out.append(']').toString();
    }

    private static String formatTag(@Nullable Format format) {
        if (format == null) {
            return " fmt=none";
        }
        return " fmt=" + format.id + "/" + format.sampleMimeType
                + (format.height > 0 ? "/" + format.width + "x" + format.height
                        + "@" + format.frameRate : "");
    }

    private static String trackName(int type) {
        switch (type) {
            case C.TRACK_TYPE_VIDEO: return "video";
            case C.TRACK_TYPE_AUDIO: return "audio";
            case C.TRACK_TYPE_TEXT: return "text";
            case C.TRACK_TYPE_DEFAULT: return "default";
            case C.TRACK_TYPE_UNKNOWN: return "unknown";
            default: return "t" + type;
        }
    }

    private static String stateName(int state) {
        switch (state) {
            case Player.STATE_IDLE: return "IDLE";
            case Player.STATE_BUFFERING: return "BUFFERING";
            case Player.STATE_READY: return "READY";
            case Player.STATE_ENDED: return "ENDED";
            default: return String.valueOf(state);
        }
    }

    private static String yn(boolean value) {
        return value ? "y" : "n";
    }
}
