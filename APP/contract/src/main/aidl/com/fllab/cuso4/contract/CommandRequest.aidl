// 设备命令请求（ext → host，同步受理；执行结果走 callback/onCommandResult）。
//
// requestId 幂等：host 保留最近 Contract.REQUEST_ID_HISTORY 个 id；重复请求不执行，
// 返回 DUPLICATE_REQUEST（或忽略并回同码）。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable CommandRequest {
    int requestId;                // >0；ext 分配，host 原样回传
    int kind;                     // Contract.COMMAND_*（1..10）
    int arg0;                     // 命令主参数（亮度/角度/序号/模式）
    int arg1;                     // 保留/次参数
    String textArg;               // MAC/设备名，≤64；可为 null
}
