// 语音意图（ext → host，oneway 投递；host 校验后执行，结果异步回 onCommandResult）。
//
// 隐私：正式链路**不传识别全文**；rawText 默认 null，仅 debug 构建/诊断可放
// ≤ Contract.MAX_RAW_TEXT 字符的片段（不是整句）。textLen 只用于诊断。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.VoiceSlots;

parcelable VoiceIntent {
    int requestId;                // 由 ext 分配；host 原样回传，用于关联结果
    int intent;                   // Contract.INTENT_*（1..16）
    VoiceSlots slots;             // 不可为 null（无槽位也要有空对象）
    int confidencePercent;        // 0..100
    int textLen;                  // 诊断：识别文本长度；不传全文
    String rawText;               // 可选，≤64；默认 null（正式链路禁止）
    long createdAtMs;             // ext 产生意图的时刻（epoch ms）
}
