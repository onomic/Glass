package app.glass.sender.shizuku;

import android.view.MotionEvent;
import android.view.Surface;

interface IGlassShellService {
    int createCarDisplay(String name, int width, int height, int dpi, in Surface surface);
    boolean resizeCarDisplay(int width, int height, int dpi, in Surface surface);
    void releaseCarDisplay();
    int getActiveDisplayId();
    boolean injectMotionEvent(in MotionEvent event);
    boolean injectKeyAction(int keyCode, int displayId);
    boolean launchActivityOnDisplay(String packageName, String className, int displayId);
    void destroy();
}
