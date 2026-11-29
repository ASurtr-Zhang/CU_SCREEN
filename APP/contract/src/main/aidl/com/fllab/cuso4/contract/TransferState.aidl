// 传输/OTA UI 状态（host → ext，≤2 Hz，供屏显）。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable TransferState {
    int phase;                    // Contract.TRANSFER_*（0..4）
    int percent;                  // 0..100
    boolean sent;                 // 已完成分发
    int errorCode;                // 0 或 ErrorCode.code
    long updatedAtMs;             // host 生成时刻（epoch ms）
}
