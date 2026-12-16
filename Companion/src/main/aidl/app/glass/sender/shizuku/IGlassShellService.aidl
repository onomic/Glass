package app.glass.sender.shizuku;

import android.os.ParcelFileDescriptor;
import android.view.MotionEvent;
import android.view.Surface;

interface IGlassShellService {
    int createSlotDisplay(int slot, String name, int width, int height, int dpi, in Surface surface);
    boolean resizeSlotDisplay(int slot, int width, int height, int dpi, in Surface surface);
    void releaseSlotDisplay(int slot);
    void releaseAllDisplays();
    int getSlotDisplayId(int slot);
    boolean injectMotionEventToDisplay(in MotionEvent event, int displayId);
    boolean injectKeyAction(int keyCode, int displayId);
    boolean injectGlobalKeyEvent(int keyCode);
    boolean triggerVoiceAssistant();
    boolean launchActivityOnDisplay(String packageName, String className, int displayId, boolean multipleTask);
    void destroy();
    boolean injectTouchPointers(int action, long downTimeMs, long eventTimeMs, int pointerCount, in int[] pointerIds, in float[] xs, in float[] ys, int displayId);
    void registerClientToken(IBinder token);
    boolean startAudioCapture(in ParcelFileDescriptor writePipe, int sampleRate, int channels);
    void stopAudioCapture();
    boolean startMicInjection(in ParcelFileDescriptor readPipe, int sampleRate, int channels);
    void stopMicInjection();
    int getAssistantAudioState();
    void ensureAssistantAudioAudible();
    boolean setPipSuppressedForPackages(in String[] packages, boolean suppress);
    String getTopPackageOnDisplay(int displayId);
    boolean setForceResizableActivities(boolean enabled);
    boolean setNavigationRoutingGuard(boolean enabled);
    void updateActiveCarDisplays(in int[] displayIds);
    boolean launchUriOnDisplay(String uriString, String packageName, int displayId);
    boolean setPhysicalDisplayPower(boolean on);
    boolean isPhysicalDisplayOff();
}
