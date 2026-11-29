// 语音意图槽位（纯数据；值来自 ext 的 NLU，host 只做范围/存在性校验）。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable VoiceSlots {
    int number;                   // 亮度值/步长等；-1 = 未给
    int deviceKind;               // 设备类别（ext 定义，host 校验用）；-1 = 未给
    int deviceIndex;              // 1 基设备序号；-1 = 未给
    String deviceName;            // 设备名/MAC 片段；可为 null
    int targetKind;               // 目标类别（本地/远程/显示）；-1 = 未给
    int angle;                    // 旋转角度 0/90/180/270；-1 = 未给
    int count;                    // 生成/连拍数量；-1 = 未给
    boolean explicitDevice;       // 用户明确指定设备
    boolean explicitTarget;       // 用户明确指定目标
}
