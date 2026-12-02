// host → ext（ext 实现，ExtService 返回的 Binder；不导出 Service）。
//
// 线程模型：所有 oneway 入站都在 ext 的 Binder 线程池执行；
// 实现必须 post 到 ext 主线程再碰 CXR/UI/FGS。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.GlassesSettings;
import com.fllab.cuso4.contract.Notice;
import com.fllab.cuso4.contract.SessionConfig;
import com.fllab.cuso4.contract.SessionState;
import com.fllab.cuso4.contract.TransferState;

interface IGlassesExt {

    /** 同步：看门狗；返回 ext 协议版本（0 = 未就绪/桩），超时 2 s。 */
    int ping();

    /** 同步：当前会话快照；attach/冷启动后 host 拉一次，超时 1 s。 */
    SessionState getSessionState();

    /** E2：CXR 音频字节转发给 ext 语音引擎（不落盘、不写日志）。 */
    oneway void onAudio(in byte[] bytes);

    /** E2：ext 语音引擎启停与总开关。 */
    oneway void startVoice();
    oneway void stopVoice();
    oneway void setVoiceEnabled(boolean enabled);

    /**
     * oneway：建立 CXR 会话；无授权 token 时只上报 AUTH_REQUIRED，
     * 不得在此弹 Activity（授权只能由 ext Setup Activity 发起）。
     */
    oneway void startSession(in SessionConfig config);

    /** oneway：关闭会话/音频/FGS；[reasonCode] 用 Contract.CLOSE_*。 */
    oneway void stopSession(int reasonCode);

    /**
     * oneway：host 权威设置回推；同 settingsVersion 幂等，小版本丢弃。
     * autoGen/autoSend/autoSleep/listenEnabled 等统一由它下发。
     */
    oneway void applySettings(in GlassesSettings settings);

    /**
     * oneway：host 事件提示；ext 用 NoticeCode 映射本地文案（host 不传整句文案）。
     * `Notice.textArg` 只放 MAC/设备名。
     */
    oneway void showNotice(in Notice notice);

    /** oneway：传输/OTA 状态（≤2 Hz），供屏显。 */
    oneway void notifyTransferState(in TransferState state);

    /** oneway：手机卡片“眼镜息屏”。 */
    oneway void requestSleep();

    /** oneway：仅 debug 构建；release 忽略。 */
    oneway void debugCommand(in String command);
}
