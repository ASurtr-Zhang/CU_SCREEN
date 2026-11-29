// 照片处理结果（ext → host 的 PhotoHandoff 之后，host → ext 回调）。
// code 用 PhotoResultCode（0..9），不是 ErrorCode。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable PhotoResult {
    int captureId;                // 对应 PhotoHandoff.captureId
    int code;                     // PhotoResultCode.code（0..9）
    int queueIndex;               // 入队位置（1 基）；-1 无
    int queueTotal;               // 入队后总数；-1 无
    int extraArg;                 // 保留；-1 无
}
