package com.newtube.mobile.player;

import androidx.annotation.Nullable;
import androidx.media3.common.util.Log;

import com.liskovsoft.smartyoutubetv2.common.misc.NetPath;

/**
 * NEWTUBE(diag-stuck-loading): routes media3's {@code MediaCodecInfo: NoSupport ...} debug lines
 * through {@link LoopProbe} instead of logcat. Each track selection logs one per unsupported
 * format and decoder, so a selection running in a loop wrote ~1000 lines/s and logd dropped
 * everything around it - including the open we needed to read. Every other media3 line is passed
 * to media3's default logger untouched.
 */
final class Media3LogFilter {
    private static boolean sInstalled;

    private Media3LogFilter() {
    }

    static synchronized void install() {
        if (sInstalled) {
            return;
        }
        sInstalled = true;
        Log.setLogger(new Log.Logger() {
            @Override
            public void d(String tag, String message, @Nullable Throwable throwable) {
                if ("MediaCodecInfo".equals(tag) && message != null
                        && message.startsWith("NoSupport")) {
                    LoopProbe.hit("media3-nosupport", NetPath.trunc(message, 110));
                    return;
                }
                Log.Logger.DEFAULT.d(tag, message, throwable);
            }

            @Override
            public void i(String tag, String message, @Nullable Throwable throwable) {
                Log.Logger.DEFAULT.i(tag, message, throwable);
            }

            @Override
            public void w(String tag, String message, @Nullable Throwable throwable) {
                Log.Logger.DEFAULT.w(tag, message, throwable);
            }

            @Override
            public void e(String tag, String message, @Nullable Throwable throwable) {
                Log.Logger.DEFAULT.e(tag, message, throwable);
            }
        });
    }
}
