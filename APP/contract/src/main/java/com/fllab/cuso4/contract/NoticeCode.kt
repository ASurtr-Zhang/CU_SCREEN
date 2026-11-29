package com.fllab.cuso4.contract

/**
 * host 事件码（`Notice.code` 的权威定义，1..20）。
 *
 * ext 用本码映射自己的 `glasses_notice_*` 文案；host **不传用户文案**
 * （`Notice.textArg` 只放 MAC/设备名）。未知码按“操作失败，请重试”处理，
 * 非开发者模式不显示数字。
 *
 * 设计依据：`_audit/DESIGN_眼镜扩展APK_V1.md` 附录 B。
 *
 * @see Notice
 * @see IGlassesExt.showNotice
 */
enum class NoticeCode(val code: Int, val fullScreen: Boolean) {
    SENT(1, fullScreen = false),
    SEND_FAILED(2, fullScreen = true),
    ERASE_FAILED(3, fullScreen = true),
    NO_FILE(4, fullScreen = true),
    FILE_BROKEN(5, fullScreen = true),
    FILE_TOO_BIG(6, fullScreen = true),
    LOW_BATTERY(7, fullScreen = true),
    NOT_CONNECTED(8, fullScreen = true),
    TRANSFERRING(9, fullScreen = false),
    REMOTE_OCCUPIED(10, fullScreen = false),
    DEVICE_BUSY(11, fullScreen = false),
    GENERATED(12, fullScreen = true),
    GENERATE_FAILED(13, fullScreen = true),
    QUEUE_FULL(14, fullScreen = true),
    OTHER_MATERIAL(15, fullScreen = true),
    IMPORTED_READ_ONLY(16, fullScreen = true),
    QUEUE_PORT_UNAVAILABLE(17, fullScreen = true),
    PHOTO_BAD(18, fullScreen = true),
    PHOTO_SAVED(19, fullScreen = false),
    PHOTO_ADDED(20, fullScreen = false);

    companion object {
        private val BY_CODE = entries.associateBy { it.code }

        @JvmStatic
        fun fromCode(code: Int): NoticeCode? = BY_CODE[code]

        /** 从 [ErrorCode]/[PhotoResultCode] 粗映射到 notice（host 可用；ext 可覆盖）。 */
        @JvmStatic
        fun fromError(error: ErrorCode): NoticeCode = when (error) {
            ErrorCode.OK -> SENT
            ErrorCode.NOT_CONNECTED -> NOT_CONNECTED
            ErrorCode.DEVICE_BUSY, ErrorCode.BUSY -> DEVICE_BUSY
            ErrorCode.TRANSFERRING -> TRANSFERRING
            ErrorCode.REMOTE_BUSY -> REMOTE_OCCUPIED
            ErrorCode.NO_LATEST_CU -> NO_FILE
            ErrorCode.FILE_CORRUPT -> FILE_BROKEN
            ErrorCode.FILE_TOO_LARGE -> FILE_TOO_BIG
            ErrorCode.LOW_BATTERY -> LOW_BATTERY
            ErrorCode.ERASE_FAILED -> ERASE_FAILED
            ErrorCode.TRANSFER_FAILED -> SEND_FAILED
            ErrorCode.OVER_TEMPERATURE -> GENERATE_FAILED
            ErrorCode.NOT_READY -> DEVICE_BUSY
            else -> GENERATE_FAILED
        }
    }
}
