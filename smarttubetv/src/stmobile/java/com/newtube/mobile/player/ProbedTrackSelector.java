package com.newtube.mobile.player;

import android.content.Context;

import androidx.annotation.Nullable;
import androidx.media3.common.C;
import androidx.media3.common.Timeline;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RendererCapabilities;
import androidx.media3.exoplayer.source.MediaSource;
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector;
import androidx.media3.exoplayer.trackselection.ExoTrackSelection;
import androidx.media3.exoplayer.upstream.BandwidthMeter;

import java.util.Arrays;

/**
 * NEWTUBE(diag-stuck-loading): a {@link DefaultTrackSelector} that reports, through
 * {@link LoopProbe}, every way a track selection can be (re)started:
 * <ul>
 *   <li>{@code selection-pass-<tag>} - each selection pass (the factory is asked for selections
 *       once per pass), with the stack that tells reselection, period preparation and preload
 *       apart;</li>
 *   <li>{@code set-parameters-<tag>} - a parameter write that changed something (only those
 *       invalidate), with the caller and the before/after of the fields we write;</li>
 *   <li>{@code invalidated-<tag>} - the playback thread acting on an invalidation;</li>
 *   <li>{@code capabilities-changed-<tag>} - a renderer reporting new capabilities.</li>
 * </ul>
 * Behaviour is unchanged: every override delegates.
 */
final class ProbedTrackSelector extends DefaultTrackSelector {
    private final String mTag;

    ProbedTrackSelector(Context context, ExoTrackSelection.Factory factory, String tag) {
        super(context, new ProbedFactory(factory, tag));
        mTag = tag;
    }

    @Override
    public void setParameters(TrackSelectionParameters parameters) {
        Parameters before = getParameters();
        super.setParameters(parameters);
        reportWrite(before);
    }

    @Override
    public void setParameters(Parameters.Builder parametersBuilder) {
        Parameters before = getParameters();
        super.setParameters(parametersBuilder);
        reportWrite(before);
    }

    private void reportWrite(Parameters before) {
        Parameters after = getParameters();
        if (before.equals(after)) {
            return;
        }
        String from = describe(before);
        String to = describe(after);
        LoopProbe.hit("set-parameters-" + mTag,
                from.equals(to) ? "changed=other " + to : "from={" + from + "} to={" + to + "}",
                /* withStack= */ true);
    }

    @Override
    public void onParametersActivated(TrackSelectionParameters parameters) {
        LoopProbe.hit("invalidated-" + mTag, parameters == null ? "params=null" : null);
        super.onParametersActivated(parameters);
    }

    @Nullable
    @Override
    public RendererCapabilities.Listener getRendererCapabilitiesListener() {
        RendererCapabilities.Listener delegate = super.getRendererCapabilitiesListener();
        if (delegate == null) {
            return null;
        }
        return new RendererCapabilities.Listener() {
            @Override
            public void onRendererCapabilitiesChanged(Renderer renderer) {
                LoopProbe.hit("capabilities-changed-" + mTag, "renderer=" + renderer.getName(),
                        /* withStack= */ true);
                delegate.onRendererCapabilitiesChanged(renderer);
            }
        };
    }

    /** The fields this app writes; enough to see two writers fighting. */
    static String describe(Parameters p) {
        StringBuilder overrides = new StringBuilder();
        for (TrackSelectionOverride override : p.overrides.values()) {
            if (overrides.length() > 0) {
                overrides.append(',');
            }
            overrides.append(trackType(override.getType())).append(':')
                    .append(override.mediaTrackGroup.id).append(override.trackIndices);
        }
        return "maxV=" + p.maxVideoWidth + "x" + p.maxVideoHeight
                + " maxFps=" + p.maxVideoFrameRate
                + " mimes=" + p.preferredVideoMimeTypes
                + " disabled=" + p.disabledTrackTypes
                + " textLang=" + p.preferredTextLanguages
                + " overrides=[" + overrides + "]";
    }

    private static String trackType(int type) {
        switch (type) {
            case C.TRACK_TYPE_VIDEO: return "video";
            case C.TRACK_TYPE_AUDIO: return "audio";
            case C.TRACK_TYPE_TEXT: return "text";
            default: return String.valueOf(type);
        }
    }

    /** Asked once per selection pass by {@code DefaultTrackSelector.selectTracks}. */
    static final class ProbedFactory implements ExoTrackSelection.Factory {
        private final ExoTrackSelection.Factory mDelegate;
        private final String mTag;

        ProbedFactory(ExoTrackSelection.Factory delegate, String tag) {
            mDelegate = delegate;
            mTag = tag;
        }

        /** The real factory (tests check it through reflection). */
        ExoTrackSelection.Factory delegate() {
            return mDelegate;
        }

        @Override
        public ExoTrackSelection[] createTrackSelections(ExoTrackSelection.Definition[] definitions,
                BandwidthMeter bandwidthMeter, MediaSource.MediaPeriodId mediaPeriodId,
                Timeline timeline) {
            ExoTrackSelection[] selections = mDelegate.createTrackSelections(definitions,
                    bandwidthMeter, mediaPeriodId, timeline);
            LoopProbe.hit("selection-pass-" + mTag, "period=" + periodTag(mediaPeriodId)
                    + " selected=" + describe(selections), /* withStack= */ true);
            return selections;
        }

        private static String periodTag(MediaSource.MediaPeriodId id) {
            return Integer.toHexString(id.periodUid.hashCode()) + "/w" + id.windowSequenceNumber;
        }

        private static String describe(ExoTrackSelection[] selections) {
            StringBuilder out = new StringBuilder("[");
            for (ExoTrackSelection selection : selections) {
                if (selection == null) {
                    continue;
                }
                if (out.length() > 1) {
                    out.append(',');
                }
                String[] ids = new String[selection.length()];
                for (int i = 0; i < ids.length; i++) {
                    ids[i] = selection.getFormat(i).id;
                }
                out.append(selection.getClass().getSimpleName()).append(Arrays.toString(ids));
            }
            return out.append(']').toString();
        }
    }
}
