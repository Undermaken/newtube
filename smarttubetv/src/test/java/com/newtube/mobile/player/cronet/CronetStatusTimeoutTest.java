package com.newtube.mobile.player.cronet;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.chromium.net.UrlRequest;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.ConscryptMode;
import org.robolectric.shadows.ShadowSystemClock;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.time.Duration;

/**
 * NEWTUBE(cronet-status): a request whose status listener Cronet never calls back must not hang
 * the loader thread: getStatus gives up after its bound and reports INVALID.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, manifest = Config.NONE)
@ConscryptMode(ConscryptMode.Mode.OFF)
public class CronetStatusTimeoutTest {

    @Test
    public void silentStatusListenerReturnsInvalidInsteadOfHanging() throws Exception {
        // media3's ConditionVariable times out on SystemClock, which Robolectric only moves when
        // told to: run the call on its own thread and move the clock past the bound.
        int[] status = {-1};
        Thread caller = new Thread(() -> {
            try {
                status[0] = invokeGetStatus(new FakeRequest(/* answer= */ false));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        caller.start();
        Thread.sleep(100);
        assertTrue("returned before the bound", caller.isAlive());
        ShadowSystemClock.advanceBy(Duration.ofSeconds(2));
        caller.join(5_000);

        assertFalse("still blocked after the bound", caller.isAlive());
        assertEquals(UrlRequest.Status.INVALID, status[0]);
    }

    @Test
    public void anAnsweredStatusIsReturnedAsBefore() throws Exception {
        assertEquals(UrlRequest.Status.READING_RESPONSE, invokeGetStatus(new FakeRequest(true)));
    }

    private static int invokeGetStatus(UrlRequest request) throws Exception {
        Method getStatus = CronetDataSource.class.getDeclaredMethod("getStatus", UrlRequest.class);
        getStatus.setAccessible(true);
        return (int) getStatus.invoke(null, request);
    }

    private static final class FakeRequest extends UrlRequest {
        private final boolean mAnswer;

        FakeRequest(boolean answer) {
            mAnswer = answer;
        }

        @Override public void start() { }
        @Override public void followRedirect() { }
        @Override public void read(ByteBuffer buffer) { }
        @Override public void cancel() { }
        @Override public boolean isDone() { return false; }

        @Override
        public void getStatus(StatusListener listener) {
            if (mAnswer) {
                listener.onStatus(Status.READING_RESPONSE);
            } // else: Cronet never calls back
        }
    }
}
