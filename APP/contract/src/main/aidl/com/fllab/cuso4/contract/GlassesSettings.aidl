// 眼镜扩展设置。host 是唯一权威：ext 改设置必须走 updateSettingsFromExt，
// host 校验/持久化后以更大的 settingsVersion 回推 applySettings。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable GlassesSettings {
    int settingsVersion;          // 单调递增；接收方只接受 > 当前版本（同版幂等）
    boolean autoGen;              // 拍完自动生成
    boolean autoSend;             // 生成成功自动分发
    boolean autoSleep;            // 自动熄屏
    boolean listenEnabled;        // 常听（KWS/ASR）开关
    boolean allowGlassesSwitch;   // 语音/眼镜切换设备是否允许
    int captureMode;              // 0 单张 / 1 多张
    int glassesBrightness;        // 眼镜显示亮度 0..100（不是 CUSO4 设备亮度）
    boolean devMode;              // 开发者模式
    int minBatteryPercent;        // 低于该电量拒绝分发/生成（默认 10）
    int sleepIdleMs;              // 自动熄屏空闲阈值（默认 10000）
    int noticeDisplayMs;          // 单条通知屏显时长（默认 10000）
}
