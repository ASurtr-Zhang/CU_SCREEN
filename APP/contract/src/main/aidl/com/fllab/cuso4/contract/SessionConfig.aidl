// host → ext：启动会话的输入（oneway startSession）。
// settings 是 host 权威设置快照；hostVersion 只用于 ext 诊断/兼容提示。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.GlassesSettings;

parcelable SessionConfig {
    String sessionId;             // host 生成；可为 null（ext 自造）
    GlassesSettings settings;     // 不可为 null
    int hostVersionCode;
    String hostVersionName;       // 可为 null
    long createdAtMs;             // epoch ms
}
