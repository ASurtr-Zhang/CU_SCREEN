// ext 会话/进程状态（ext → host，≤1 Hz；发送失败/阻塞原因也在这里）。
// host 只展示/转发，不替 ext 改会话。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable SessionState {
    int phase;                    // Contract.SESSION_*（1..7）
    int blocker;                  // Contract.BLOCKER_*（0..14）
    int closeReason;              // Contract.CLOSE_*；0 = 未关闭
    long sinceMs;                 // 进入当前 phase 的时刻（epoch ms）
    int lastErrorCode;            // 0 或 ErrorCode.code
    boolean modelReady;           // ASR/KWS 模型可用
    boolean voiceReady;           // 语音链路可用
    int kwsHits;                  // 唤醒次数（诊断）
    int commands;                 // 已执行命令数（诊断）
    int listenState;              // Contract.LISTEN_*（0..3）
    boolean notificationsGranted;
    boolean batteryUnrestricted;
    boolean serviceRunning;       // ext FGS 是否在跑
    int captureMode;              // 0 单张 / 1 多张（回显）
    int intervalSec;              // 保留；当前恒 0（P3c 已删 5 s 间隔）
    int extVersionCode;
    int pausedReason;             // 0 无 / 1 AI_ASSIST / 2 BT_DISCONNECTED（E2）
}
