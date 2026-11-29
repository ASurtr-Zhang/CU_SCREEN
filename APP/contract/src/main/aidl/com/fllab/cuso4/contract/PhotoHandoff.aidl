// 照片交接（ext → host，oneway；PFD 是唯一允许跨进程的数据面“例外”）。
//
// fd 所有权：
//  - Binder 会 dup fd；调用方在调用返回后可立即关闭本地 fd；
//  - 接收方（host）必须在 finally 关闭自己那份，并按 size/尺寸/mime 校验；
//  - 不得在 Binder 里传图片字节数组（事务 <1 MiB）。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

import android.os.ParcelFileDescriptor;

parcelable PhotoHandoff {
    int captureId;                // ext 分配；host 原样回传 PhotoResult
    int mode;                     // 0 单张 / 1 多张
    long capturedAtMs;            // 拍摄时刻（epoch ms）
    long sizeBytes;               // 期望字节数；0 = 未知（host 以实际读取为准）
    int width;                    // 像素；0 = 未知
    int height;                   // 像素；0 = 未知
    String mime;                  // image/jpeg 等；可为 null
    ParcelFileDescriptor fd;      // 只读 fd；可为 null（表示失败/空交接，host 返回 INVALID_ARGUMENT）
}
