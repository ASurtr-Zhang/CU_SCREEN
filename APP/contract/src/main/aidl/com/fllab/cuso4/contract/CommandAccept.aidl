// 命令受理结果（同步返回）。accepted=false 时**不会**再有 onCommandResult。
// 拒绝发生在执行前：未连接/忙/参数非法/限流/不允许等。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable CommandAccept {
    boolean accepted;
    int rejectCode;               // ErrorCode.code；accepted=true 时为 0
}
