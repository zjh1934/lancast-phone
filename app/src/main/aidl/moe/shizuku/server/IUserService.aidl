package moe.shizuku.server;

import android.view.Surface;

interface IUserService {
    void destroy();
    String exec(String command);
    int injectInput(int displayId, int action, int keycode);
    int injectTouch(int displayId, int action, int x, int y);
    int startApp(int displayId, String component);
    int createVirtualDisplay(in Surface surface, int w, int h, int dpi);
    void releaseVirtualDisplay();
    int uid();
}
