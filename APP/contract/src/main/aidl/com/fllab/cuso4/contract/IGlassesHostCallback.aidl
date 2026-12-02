// host 事件回调（host 调用；ext 实现并注册）。
//
// 全部 oneway：host 的专用推送线程发出，ext 在 Binder 线程池收到后必须 post 主线程。
// 丢包策略：facts 用 seq 丢弃旧包；命令结果按 requestId 只处理一次；
// transfer 可丢中间帧（只显示最新）；notice 可丢同码重复。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.CommandResult;
import com.fllab.cuso4.contract.DeviceFacts;
import com.fllab.cuso4.contract.Notice;
import com.fllab.cuso4.contract.PhotoResult;
import com.fllab.cuso4.contract.TransferState;

interface IGlassesHostCallback {

    /** facts 变化（≤1 Hz；受 Demand 控制）。[DeviceFacts.seq] 旧包丢弃。 */
    oneway void onDeviceFactsChanged(in DeviceFacts facts);

    /** 命令最终结果（按 requestId 关联；每个 requestId 只回一次）。 */
    oneway void onCommandResult(in CommandResult result);

    /** 传输/OTA 状态（≤2 Hz）。 */
    oneway void onTransferStateChanged(in TransferState state);

    /** host 事件（发送/失败/低电/无文件等）→ ext 映射本地文案。 */
    oneway void onNotice(in Notice notice);

    /** 照片已经落盘/入队/单张生成完成的结果（E2；按 captureId 关联）。 */
    oneway void onPhotoResult(in PhotoResult result);
}
