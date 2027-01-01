package dev.n2k02.adb.core;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;
import android.widget.TextView;
import java.io.StringReader;
import java.util.Arrays;

/** Test-only minified consumer of the same shipped AAR; no shell or network. */
public final class FrameSmokeActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        try {
            String begin = "__adbcore_smoke-BEGIN";
            String end = "__adbcore_smoke-END";
            char[] data = new char[9000];
            Arrays.fill(data, 'a');
            String body = new String(data) + "\r\n café 😀  ";
            String frame = "echo\r\n" + begin + " \t\u00a0\r\n" + body + "\r\n" +
                    end + "\u2003\r\n" + begin + "\nnext\n" + end;
            ShellResponseReader nativeReader = new ShellResponseReader(new StringReader(frame), 1048576, 8388608, 8192, true);
            ShellResponseReader fallback = new ShellResponseReader(new StringReader(frame), 1048576, 8388608, 8192, false);
            String expected = new String(data) + "\n café 😀";
            String nativeBody = nativeReader.response(begin, end);
            String fallbackBody = fallback.response(begin, end);
            if (!expected.equals(fallbackBody)) throw new AssertionError("fallback framing length=" + fallbackBody.length());
            if (!expected.equals(nativeBody)) throw new AssertionError("native framing length=" + nativeBody.length());
            if (!"next".equals(nativeReader.response(begin, end))) throw new AssertionError("native read-ahead");
            if (!"next".equals(fallback.response(begin, end))) throw new AssertionError("fallback read-ahead");
            if (nativeReader.nativeScanCountForTesting() < 1 || fallback.nativeScanCountForTesting() != 0) {
                throw new AssertionError("live JNI count=" + nativeReader.nativeScanCountForTesting() +
                        ", fallback count=" + fallback.nativeScanCountForTesting());
            }
            try {
                ShellResponseReader limited = new ShellResponseReader(new StringReader(frame), 1048576, 4096, 8192, true);
                limited.response(begin, end);
                throw new AssertionError("oversized frame returned");
            } catch (Throwable expectedLimit) {
                if (!(expectedLimit instanceof AdbShellFrameLimitException)) throw expectedLimit;
            }
            long[] metrics = new long[20];
            if (!NativeDelimiterScan.summarizeTelemetry(new long[]{1,10,1,1,20,0,3,99,1}, metrics)
                    || metrics[4] != 2 || metrics[5] != 1 || metrics[6] != 10 || metrics[7] != 20
                    || metrics[12] != 1 || metrics[14] != 99 || metrics[15] != 99) {
                throw new AssertionError("live native telemetry parity");
            }
            TextView status = new TextView(this);
            status.setText("Native ADB parser: passed");
            setContentView(status);
            Log.i("AdbFrameSmoke", "nativeParserSmoke=pass chunks=" + nativeReader.nativeScanCountForTesting());
        } catch (Throwable failure) {
            Log.e("AdbFrameSmoke", "nativeParserSmoke=fail", failure);
            throw new IllegalStateException("ADB frame smoke failed", failure);
        }
    }
}
