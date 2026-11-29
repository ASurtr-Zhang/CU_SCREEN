// 设备行事实（只读快照的一项）。host 按“最近使用序”生成，ext 不重算次序/状态。
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable DeviceRow {
    int index;                    // 1 基次序（与手机设备页一致）
    String mac;                   // 可为 null
    String name;                  // 原始设备名，可为 null；短名由 ext 的 ViewCodec 生成
    String sn;                    // 可为 null
    int state;                    // S1..S6（Contract.DEVICE_STATE_MIN..MAX）
    boolean connected;            // 当前连接
    int batteryPercent;           // -1 未知
    boolean groupManaged;         // 组管理（只读）
    boolean remoteExecuting;      // 组远控执行中（只读）
}
