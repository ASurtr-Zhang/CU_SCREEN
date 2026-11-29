// host 事件 → ext 映射文案（host 不传用户文案，只传码 + 少量标识）。
// code 用 NoticeCode（1..20）；textArg 只允许 MAC/设备名（≤64），不得放整句文案。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable Notice {
    int code;                     // NoticeCode.code（1..20）
    int level;                    // 0 信息 / 1 警告 / 2 错误
    int arg0;                     // 数值参数（例如队列序号）
    int arg1;                     // 数值参数
    String textArg;               // MAC/设备名；可为 null
    int ttlMs;                    // 屏显时长；0 = 用 ext 默认
}
