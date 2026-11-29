// host 权威的设备事实快照（1 Hz 推送；requestDeviceFacts 同步取一次）。
//
// 约定：
//  - 未知数值 = -1，温度未知 = NaN；断开连接时实时值清空（避免显示上一台）；
//  - devices 为空数组（不是 null）；最多 Contract.MAX_DEVICES 行；
//  - latestCu 只给元数据（present/size/mtime/source），path 恒空；
//  - seq/generatedAtMs 用于丢弃旧包：接收方发现 seq 不比已收的大就丢。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

import com.fllab.cuso4.contract.CuMeta;
import com.fllab.cuso4.contract.DeviceRow;

parcelable DeviceFacts {
    long seq;                     // 单调递增；0 = 尚无快照
    long generatedAtMs;           // host 生成时刻（epoch ms）
    boolean connected;            // 当前是否连接 CUSO4
    String currentName;           // 可为 null
    String currentMac;            // 可为 null
    int batteryPercent;           // -1 未知，否则 0..100
    int charging;                 // -1 未知 / 0 未充 / 1 充电
    int lowBattery;               // 0 正常 / 1 低电
    float temperatureC;           // NaN 未知；否则 -40..125
    int playState;                // 0 未知 / 1 待机 / 2 播放 / 3 暂停
    int brightnessPercent;        // CUSO4 设备亮度 0..100；-1 未知
    boolean generating;           // 生成中
    int generatePercent;          // 0..100
    boolean generated;            // 最新一次生成成功
    boolean transferring;         // 分发/OTA 中
    int transferPercent;          // 0..100
    boolean sent;                 // 最近一次分发完成
    int latestFileAgeSec;         // 最新 .cu 年龄（秒）；-1 无
    CuMeta latestCu;              // 最新 .cu 元数据（present=false 表示无）
    int queueSize;                // 队列条数
    int queueCapacity;            // 队列容量；0 = 未知
    boolean queueBlocked;         // 队列里有非图片素材
    boolean queuePortAvailable;   // 队列端口可用（依赖 host Activity）
    int groupManagedCount;        // 组管理设备数
    DeviceRow[] devices;          // 最近使用序；空数组（不是 null）
}
