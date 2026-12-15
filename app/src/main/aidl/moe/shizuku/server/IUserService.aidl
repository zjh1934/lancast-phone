package moe.shizuku.server;

import android.view.Surface;

interface IUserService {
    void destroy();
    String exec(String command);
    int createVirtualDisplay(in Surface surface, int w, int h, int dpi);
    void releaseVirtualDisplay();
    int uid();
}
