package com.liskovsoft.smartyoutubetv2.common.app.models.playback.controllers;

import static org.junit.Assert.assertEquals;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.os.Looper;

import com.liskovsoft.smartyoutubetv2.common.app.models.data.Video;
import com.liskovsoft.smartyoutubetv2.common.app.views.PlaybackView;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.annotation.LooperMode;

import java.lang.reflect.Proxy;
import java.time.Duration;

/**
 * NEWTUBE(history-sync): the resume position goes out every 30 s while playing, and on every
 * pause/stop of any activity of the app while a video is loaded.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE, application = Application.class)
@ConscryptMode(ConscryptMode.Mode.OFF)
@LooperMode(LooperMode.Mode.PAUSED)
public class VideoStateControllerHistorySyncTest {
    private static final Duration TICK = Duration.ofMillis(VideoStateController.HISTORY_SYNC_INTERVAL_MS);
    private VideoStateController controller;
    private boolean playing;
    private boolean containsMedia = true;
    private int syncs;

    @Before
    public void setUp() {
        Context context = RuntimeEnvironment.getApplication();
        Video current = new Video();
        current.videoId = "current";

        PlaybackView player = (PlaybackView) Proxy.newProxyInstance(
                PlaybackView.class.getClassLoader(), new Class<?>[] {PlaybackView.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getVideo": return current;
                        case "isPlaying": return playing;
                        case "isEngineInitialized": return true;
                        case "containsMedia": return containsMedia;
                        default: return defaultValue(method.getReturnType());
                    }
                });
        controller = new VideoStateController() {
            @Override public PlaybackView getPlayer() { return player; }
            @Override public Video getVideo() { return current; }
            @Override public Context getContext() { return context; }
            @Override void syncHistory() { syncs++; }
        };
    }

    @Test
    public void syncsEveryThirtySecondsWhilePlaying() {
        play();

        idle(TICK.minusMillis(1));
        assertEquals(0, syncs);
        idle(Duration.ofMillis(1));
        assertEquals(1, syncs);
        idle(TICK.multipliedBy(3));
        assertEquals(4, syncs);
    }

    @Test
    public void pauseStopsTheTickAndPlayRestartsIt() {
        play();
        idle(TICK);
        assertEquals(1, syncs);

        playing = false;
        controller.onPause();
        idle(TICK.multipliedBy(4));
        assertEquals(1, syncs);

        play();
        idle(TICK);
        assertEquals(2, syncs);
    }

    @Test
    public void notPlayingAtTheTickStopsIt() {
        play();
        playing = false; // e.g. buffering after a stall, no onPause
        idle(TICK.multipliedBy(4));
        assertEquals(0, syncs);
    }

    @Test
    public void releasingTheEngineStopsTheTick() {
        controller.onEngineInitialized();
        play();
        controller.onEngineReleased();
        int afterRelease = syncs;
        idle(TICK.multipliedBy(4));
        assertEquals(afterRelease, syncs);
    }

    @Test
    public void everyActivityPauseAndStopSyncsWhileAVideoIsLoaded() {
        controller.onEngineInitialized();
        ActivityController<Activity> activity = Robolectric.buildActivity(Activity.class).setup();

        activity.pause();
        assertEquals(1, syncs);
        activity.stop();
        assertEquals(2, syncs);
    }

    @Test
    public void noActivitySyncWithoutAVideoOrAfterRelease() {
        controller.onEngineInitialized();
        containsMedia = false;
        ActivityController<Activity> first = Robolectric.buildActivity(Activity.class).setup();
        first.pause().stop();
        assertEquals(0, syncs);

        containsMedia = true;
        controller.onEngineReleased();
        int afterRelease = syncs;
        ActivityController<Activity> second = Robolectric.buildActivity(Activity.class).setup();
        second.pause().stop();
        assertEquals(afterRelease, syncs);
    }

    private void play() {
        playing = true;
        controller.onPlay();
    }

    private static void idle(Duration duration) {
        shadowOf(Looper.getMainLooper()).idleFor(duration);
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }
}
