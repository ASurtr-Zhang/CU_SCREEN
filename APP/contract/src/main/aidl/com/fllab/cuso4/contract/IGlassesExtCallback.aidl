// ext 事件回调（ext 调用；host 实现，attach 后由 getExtCallback() 取得）。
//
// 全部 oneway：ext 在 Binder 线程池发出（不阻塞主线程），host 收到后 post 主线程。
//  - session：ext 会话/阻塞原因（≤1 Hz）；
//  - photo：ext 本地拍照/交接结果（captureId 关联）；
//  - voice：ext 本地执行的意图结果（拍照/熄屏/亮屏等不跨进程执行的步骤）。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.CommandResult;
import com.fllab.cuso4.contract.PhotoResult;
import com.fllab.cuso4.contract.SessionState;

interface IGlassesExtCallback {

    /** ext 会话状态变化（≤1 Hz）；host 只展示/记录，不替 ext 改会话。 */
    oneway void onSessionStateChanged(in SessionState state);

    /** 照片已就绪/已交接（按 captureId 关联；与 IGlassesHost.openPhotoHandoff 配套）。 */
    oneway void onPhotoReady(in PhotoResult result);

    /** ext 本地执行的语音意图结果（拍照/熄屏/亮屏）；远程命令结果走 IGlassesHostCallback。 */
    oneway void onVoiceIntentResult(in CommandResult result);

    /**
     * E2 语音事件：kind = Contract.VOICE_EVENT_*。
     * WAKE 无 text；COMMAND 携带识别文本/耗时；FAILED 带原因码；STATUS 带计数/就绪/错误。
     */
    oneway void onVoiceEvent(int kind, String text, long decodeMs,
                             int kwsHits, int commands, boolean ready, String error);
}
