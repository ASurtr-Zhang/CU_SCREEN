// ext → host（host 实现，Binder 由 ExtHostService 导出）。
//
// 线程模型（设计 §4.6）：
//  - 所有入站方法在 Binder 线程池；实现除同步 getter/内存操作外一律 post 主线程；
//  - executeCommand 只做受理（校验/限流/幂等），执行异步，结果走 IGlassesHostCallback；
//  - 所有 oneway 方法调用方不等待；实现仍可能抛 DeadObjectException/RemoteException。
//
// 握手顺序：
//   ext bindService → getProtocolInfo() 预检 → attach(extInfo, IGlassesExt, hostCallback)
//   → host 复验 uid/包/签名 → 返回 AttachResult + linkToDeath(ext)
//   → ext 调 getExtCallback() 取得 host 的 IGlassesExtCallback（用于 session/photo/intent 事件）
//   → host applySettings/startSession → 业务。
// attach 幂等：同 uid/包重复 attach 替换旧 IGlassesExt 并重新 linkToDeath。
package com.fllab.cuso4.contract;

import android.os.ParcelFileDescriptor;
import com.fllab.cuso4.contract.AttachResult;
import com.fllab.cuso4.contract.CommandAccept;
import com.fllab.cuso4.contract.CommandRequest;
import com.fllab.cuso4.contract.CuMeta;
import com.fllab.cuso4.contract.DeviceFacts;
import com.fllab.cuso4.contract.IGlassesExt;
import com.fllab.cuso4.contract.IGlassesExtCallback;
import com.fllab.cuso4.contract.IGlassesHostCallback;
import com.fllab.cuso4.contract.PhotoHandoff;
import com.fllab.cuso4.contract.ProtocolInfo;
import com.fllab.cuso4.contract.VoiceIntent;

interface IGlassesHost {

    /** 同步：返回 host 的 [ProtocolInfo]（常量/缓存）；超时 1 s。 */
    ProtocolInfo getProtocolInfo();

    /**
     * 同步：注册 ext 并协商版本/能力；超时 [Contract.TIMEOUT_ATTACH_MS]。
     * [ext] 为 ext 实现的 `IGlassesExt.Stub`；[hostCallback] 为 ext 实现的推送回调。
     * 失败返回 code；不抛异常表示会话可用。
     */
    AttachResult attach(in ProtocolInfo extInfo, in IGlassesExt ext, in IGlassesHostCallback hostCallback);

    /** 同步：幂等解绑；host 清 IGlassesExt/death、进 EXT_DETACHED；超时 1 s。 */
    void detach(in IGlassesExt ext);

    /**
     * 同步：取 host 实现的 `IGlassesExtCallback`（attach 成功后调用一次并缓存）。
     * host 若未 attach 返回 null；ext 不得在未 attach 时调用业务方法。
     */
    IGlassesExtCallback getExtCallback();

    /** 同步：看门狗；返回 host 协议版本（0 = 未就绪/桩），超时 [Contract.TIMEOUT_PING_MS]。 */
    int ping();

    /** 同步：读取 host 的 @Volatile 事实快照；超时 [Contract.TIMEOUT_FACTS_MS]。 */
    DeviceFacts requestDeviceFacts();

    /** 同步：只给最新 `.cu` 元数据（path 为空）；超时 2 s。 */
    CuMeta getLatestCu();

    /**
     * 同步：仅受理/拒绝，超时 [Contract.TIMEOUT_ACCEPT_MS]。
     * [callback] 只用于本次结果（可为 null；null 时走 attach 注册的 hostCallback）。
     * 受理后最终结果异步回调 [IGlassesHostCallback.onCommandResult]，只回一次。
     */
    CommandAccept executeCommand(in CommandRequest command, in IGlassesHostCallback callback);

    /**
     * oneway：把已拍照片的只读 PFD 交给 host；host 复制/校验/入队或单张生成，
     * 结果走 [IGlassesExtCallback.onPhotoReady]（按 captureId 关联）。
     * fd 由 ext 打开，Binder dup；ext 调用返回后可立即关闭本地 fd。
     */
    oneway void openPhotoHandoff(in PhotoHandoff handoff);

    /**
     * oneway：投递语音意图；host 做槽位校验/执行，结果走
     * [IGlassesHostCallback.onCommandResult]（按 requestId 关联）。
     * 识别全文不跨进程（见 VoiceIntent.rawText 约定）。
     */
    oneway void deliverVoiceIntent(in VoiceIntent intent);

    /** oneway：仅 debug 构建；release 忽略（屏幕/拍照/语音注入/诊断转发）。 */
    oneway void debugCommand(in String command);
}
