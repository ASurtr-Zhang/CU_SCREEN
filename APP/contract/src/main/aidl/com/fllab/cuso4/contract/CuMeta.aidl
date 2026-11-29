// 最新 .cu 的只读元数据。
//
// 安全约定（设计 §5.2）：host 私有目录对 ext 不可读，因此跨进程的 path 必须为空；
// ext 不得依赖/读取 path，分发只能由 host 执行。字段保留给 host 本地诊断/E1 对齐，
// 若未来确需跨进程路径，必须重新评估隐私与权限模型。
//
// 字段顺序 = wire 顺序，只允许末尾追加。
package com.fllab.cuso4.contract;

parcelable CuMeta {
    boolean present;              // false = 没有最新文件（其余字段可忽略）
    String displayName;           // 文件名（如 newest.cu），不含绝对路径；可为 null
    String path;                  // 诊断预留；跨进程必须为空字符串 ""（不是 null）
    long sizeBytes;               // 文件字节数；0 = 未知/不存在
    long updatedAtMs;             // mtime（epoch ms）；0 = 未知
    int records;                  // 记录条数
    long durationMs;              // 文件头总时长
    boolean valid;                // host 校验通过
    int source;                   // 0 眼镜单张 / 1 手机队列 / 2 兜底扫描
    String generator;             // 生成者标识（host 内部名，不是用户文案）；可为 null
    int errorCode;                // 最近一次校验/生成错误；0 = 无
}
