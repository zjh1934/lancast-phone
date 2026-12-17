package com.lancast.phone;

// 中继服务(运行在 shell 进程)向应用进程回报状态
oneway interface IRelayCallback {
    void onState(int state, String message);
}
