package app.seb3thehacker.gearslip.shizuku;

import android.os.ParcelFileDescriptor;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

// The part of Gearslip that Shizuku runs as the shell user, with the same powers as adb.
interface IShellService {
    // Shizuku's own transaction code for ending the service process.
    void destroy() = 16777114;

    // Runs a shell command and returns its exit code. Only Gearslip's own fixed commands.
    int run(String command) = 1;

    // A display drawn into [surface] that any app can be started on. Returns its id, or -1.
    int createDisplay(in Surface surface, int width, int height, int densityDpi) = 2;

    // Starts [component] (package/activity) on the display. Returns am's exit code.
    int launch(String component, int displayId) = 3;

    // The package whose activity is on top of the display, or null when it's empty.
    String topPackage(int displayId) = 4;

    oneway void injectMotion(in MotionEvent event, int displayId) = 5;

    oneway void injectKey(in KeyEvent event, int displayId) = 6;

    void releaseDisplay(int displayId) = 7;

    // Records what the phone plays but ringtones, alarms, calls, navigation voice and
    // notification sounds, as Android Auto does, at full level whatever the phone's volume, and
    // hands back the read end of a pipe of 16-bit PCM. Null when the recording can't start.
    ParcelFileDescriptor startAudio(int sampleRate, int channels) = 8;

    void stopAudio() = 9;

    // Why the last startAudio returned null, or null when it didn't.
    String audioError() = 10;

    // Takes navigation voice (Waze, Google Maps, any map app) off the phone's speaker, as Android
    // Auto does, and hands back the read end of a pipe of it as 16-bit PCM. Null when it can't.
    ParcelFileDescriptor startGuidance(int sampleRate, int channels) = 11;

    void stopGuidance() = 12;

    // Why the last startGuidance returned null, or null when it didn't.
    String guidanceError() = 13;

    // Takes notification and system sounds off the phone's speaker, for the car's directions
    // channel, and hands back the read end of a pipe of them as 16-bit PCM. Null when it can't.
    ParcelFileDescriptor startAlerts(int sampleRate, int channels) = 14;

    void stopAlerts() = 15;

    // Why the last startAlerts returned null, or null when it didn't.
    String alertsError() = 16;

    // A secure copy of the phone's own screen drawn into [surface], so apps that block screenshots
    // (FLAG_SECURE) show instead of going black. Only works when Shizuku runs as root: the shell
    // user may not capture secure content. Returns the display's id for releaseDisplay, or -1.
    int createMirror(in Surface surface, int width, int height, int densityDpi) = 17;

    // Runs a shell command and returns what it printed, stdout and stderr together. Only
    // Gearslip's own fixed commands.
    String output(String command) = 18;
}
