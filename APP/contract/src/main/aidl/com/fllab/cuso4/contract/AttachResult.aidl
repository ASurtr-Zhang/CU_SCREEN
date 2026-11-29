// attach 结果（host → ext，同步返回）。code 用 ErrorCode 的 attach/协商子集。
// 成功时 hostInfo/negotiatedCaps 有效；失败时 ext 按 code 停会话/提示，不得继续调用。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.ProtocolInfo;

parcelable AttachResult {
    int code;                     // ErrorCode.code；0 = OK
    ProtocolInfo hostInfo;        // host 协议/能力/版本（失败时也可能有，用于诊断）
    int negotiatedCaps;           // 协商后的已知能力并集
    int missingCaps;              // CAPABILITY_MISSING 时缺失的必需位
    int minExtVersionCode;        // host 接受的 ext 下限（回显）
    int maxExtVersionCode;        // host 接受的 ext 上限；0 = 无上限
    long attachedAtMs;            // host 处理 attach 的时刻（epoch ms）
}
