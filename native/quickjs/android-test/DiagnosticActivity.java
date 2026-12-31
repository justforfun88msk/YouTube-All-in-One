package ru.charikov.ytmcar.diagtest;
import android.app.Activity;
import android.os.Bundle;
import android.os.Build;
import android.webkit.WebView;
import android.widget.TextView;
import android.util.Log;
import ru.charikov.ytmcar.ui.QuickJsDiagnostics;
public final class DiagnosticActivity extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        TextView tv = new TextView(this);
        setContentView(tv);
        final String version;
        String v;
        try {
            android.content.pm.PackageInfo info = WebView.getCurrentWebViewPackage();
            v = info == null ? "unknown" : info.versionName;
        } catch (RuntimeException | LinkageError e) { v = "unavailable"; }
        version = v;
        tv.setText("Checking local scripts...");
        new Thread(() -> {
            String result = QuickJsDiagnostics.runOfflineCheck();
            String text = "Android API " + Build.VERSION.SDK_INT + ", WebView " + version + ", " + result;
            Log.i("QJS_DIAG_TEST", text);
            runOnUiThread(() -> tv.setText(text));
        }, "diag-test").start();
    }
}
