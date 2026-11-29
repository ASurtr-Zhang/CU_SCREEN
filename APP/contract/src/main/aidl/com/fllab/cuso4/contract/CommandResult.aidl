// 命令最终结果（host → ext，oneway；按 requestId 关联，只回一次）。
// code 取 ErrorCode 的 0..16（命令结果子集）。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable CommandResult {
    int requestId;                // 对应 CommandRequest.requestId
    int code;                     // ErrorCode.code（0 OK / 1..16 失败）
    int value;                    // 命令相关值（例如生效亮度）；-1 无
    boolean effective;            // 设备是否已确认生效
    int extraArg;                 // 保留；-1 无
}
