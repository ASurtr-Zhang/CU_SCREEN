package com.asurtr.cuso4__v1.util

/**
 * 「导出 .cu」目标文件名后缀判定（BUG 修复，2026-11-11）。
 *
 * ## 缺陷原貌（真机必现：导出 → 保存到「下载」→ 弹「文件名必须以 .cu 结尾」）
 *
 * 导出走 `ActivityResultContracts.CreateDocument`（SAF）。返回的 Uri 形如
 * `content://<provider>/document/<documentId>` —— **最后一段是 provider 的 documentId，不是文件名**：
 *  · 系统「下载」provider（DocumentsUI 默认落点）：`…/document/msf%3A1794329238868`
 *    ⇒ `lastPathSegment` = `msf:1794329238868`（不透明 ID，永远不以 .cu 结尾）；
 *  · 系统「文件」provider：`…/document/primary%3ADownload%2Ffoo.cu`
 *    ⇒ `lastPathSegment` = `primary:Download/foo.cu`（碰巧带文件名，旧逻辑看起来正常）。
 *
 * 所以旧实现 `uri.lastPathSegment.endsWith(".cu")` 在「下载」落点 100% 误判：用户明明保存为
 * `CUSO4_export_xxx.cu`（SAF 已按建议名建了空文件），App 仍拒绝写入并提示缺后缀。
 *
 * ⇒ **真实文件名必须查 `ContentResolver` 的 [android.provider.OpenableColumns.DISPLAY_NAME]**
 *   （查询在 UI 层做：`ImageQueueFragment.queryDisplayName`），本对象只保留**纯函数判定口径**，
 *   便于 JVM 单测钉住，不需要 Android 框架。
 */
object CuExportName {

    /** 导出文件后缀（大小写不敏感）。 */
    const val EXTENSION = ".cu"

    /** 名称是否以 `.cu` 结尾（去首尾空白、大小写不敏感）。 */
    fun hasCuExtension(name: String?): Boolean =
        name?.trim()?.endsWith(EXTENSION, ignoreCase = true) == true

    /**
     * 实际用于判定的候选名：**displayName 优先**（provider 查询到的真实文件名，去首尾空白），
     * 查不到时退回 `lastPathSegment`（兼容「文件」provider 那种带文件名的 documentId）。
     * 两处都为空白 ⇒ 返回 null。
     */
    fun resolveCheckName(displayName: String?, lastPathSegment: String?): String? =
        displayName?.trim()?.takeIf { it.isNotBlank() }
            ?: lastPathSegment?.trim()?.takeIf { it.isNotBlank() }

    /**
     * 是否允许写盘。
     *
     * 口径：displayName 可读 ⇒ 以它为准（写死不可用 lastPathSegment 的 `.cu` 翻案：
     * 用户在保存框里改成 `foo.txt` 时，即使 documentId 碰巧含 `.cu` 也必须拦）；
     * displayName 读不到 ⇒ 退回 lastPathSegment 再判；两处都拿不到 ⇒ **放行**
     * （无法验证时不应误伤，SAF 已按建议名创建了文档）。
     */
    fun isAllowed(displayName: String?, lastPathSegment: String?): Boolean {
        val name = resolveCheckName(displayName, lastPathSegment) ?: return true
        return hasCuExtension(name)
    }
}
