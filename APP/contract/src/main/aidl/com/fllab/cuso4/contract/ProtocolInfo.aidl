// 眼镜扩展 APK 跨进程契约 · 协议/能力声明（E0）
//
// 字段顺序 = wire 顺序，只允许末尾追加（改序/删字段必须 PROTOCOL_VERSION+1）。
// host 与 ext 各自声明自己的 role/caps/version；attach 时双方交换。
package com.fllab.cuso4.contract;

parcelable ProtocolInfo {
    int protocolVersion;          // 必须等于 Contract.PROTOCOL_VERSION（当前 1）
    int role;                     // Contract.ROLE_HOST / ROLE_EXT
    int versionCode;              // host: git count；ext: 独立递增
    String versionName;           // 可为 null；只用于诊断/文案，不参与判断
    int caps;                     // 本端能力位（ext 用 EXT_*，host 用 HOST_*）
    int minPeerVersionCode;       // 本端要求对端的最低 versionCode；0 = 不要求
    int maxPeerVersionCode;       // 本端允许对端的最高 versionCode；0 = 不设上限
    String packageName;           // 本端 applicationId（host 侧复验调用方用）
}
