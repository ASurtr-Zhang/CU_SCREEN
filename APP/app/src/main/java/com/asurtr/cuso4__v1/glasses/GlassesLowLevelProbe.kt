package com.asurtr.cuso4__v1.glasses

import com.rokid.cxr.session.CxrSession
import com.rokid.sprite.aiapp.externalapp.IImageStreamCallback
import java.lang.reflect.Field

/**
 * **P0 低层图像通道探测**（V2 附录 B 的“额外机会”）。
 *
 * 背景（本机 AAR 字节码实测）：
 *  · `com.rokid.sprite.aiapp.externalapp.IImageStreamCallback` /
 *    `IMediaStreamService.registerImageCallback(...)` 确实存在于 CXR-L 1.1.2 的
 *    `classes.jar`，但属于 **AI App 内部 AIDL**，不是 `CxrSession` 的公开能力；
 *  · 高层 `takePhoto` 的 `IImageCallback` 就是由 SDK 在 `onServiceConnected` 时用
 *    `registerImageCallback` 注册到同一个服务上的，所以它**不是连续图像流**，
 *    而是“单次拍照结果”的底层通道（`CxrSessionImpl$createImageCallback$1` 只转发
 *    `onImageReceived(byte[])`）。
 *
 * 本类只做**一次性探测**：
 *  1. 反射拿到 SDK 会话内部已绑定的 `ExternalAppClient` 与 `IMediaStreamService`；
 *  2. 用 `registerImageCallback` 注册一个探针回调，记录返回值；
 *  3. 立即 `unregister` 并**恢复 SDK 原回调**（避免影响后续拍照）；
 *  4. 读 `isCustomViewOpened` / `getCurrentCustomViewData`，用于 P0 屏幕内容验收。
 *
 * **控制器/拍照绝不依赖本类的返回结果**；任何一步失败都只进诊断。
 * 反射依赖当前 AAR 的字段形状（R8 未开启），版本升级后探测会自动变为“不可用”，
 * 不会让主流程崩溃。
 */
internal class GlassesLowLevelProbe(private val diag: GlassesDiag) {

    data class Report(
        val callbackClassPresent: Boolean,
        val serviceClassPresent: Boolean,
        val registerMethodPresent: Boolean,
        val serviceBound: Boolean,
        val registered: Boolean?,
        val unregistered: Boolean?,
        val restored: Boolean?,
        val viewOpened: Boolean?,
        val currentViewData: String?,
        val probeImageCount: Int,
        val error: String?,
    ) {        /** 单行摘要（诊断/报告用；不含 token）。 */
        fun summary(): String = buildString {
            append("callbackClass=").append(callbackClassPresent)
            append(" serviceClass=").append(serviceClassPresent)
            append(" registerMethod=").append(registerMethodPresent)
            append(" serviceBound=").append(serviceBound)
            append(" registered=").append(registered)
            append(" unregistered=").append(unregistered)
            append(" restored=").append(restored)
            append(" viewOpened=").append(viewOpened)
            append(" probeImages=").append(probeImageCount)
            if (error != null) append(" error=").append(error)
        }

        fun viewDataForReport(): String =
            currentViewData ?: "<null>"
    }

    /** 当前屏内容的只读快照（P1 逐屏验收）。 */
    data class ViewSnapshot(val opened: Boolean?, val json: String?)

    @Volatile
    private var probeImageCount = 0

    fun run(session: CxrSession): Report {
        val callbackClass = runCatching { Class.forName(CALLBACK_CLASS) }.getOrNull()
        val serviceClass = runCatching { Class.forName(SERVICE_CLASS) }.getOrNull()
        val registerMethod = serviceClass?.methods?.firstOrNull {
            it.name == "registerImageCallback" && it.parameterTypes.size == 1
        }
        val error = StringBuilder()

        var serviceBound = false
        var registered: Boolean? = null
        var unregistered: Boolean? = null
        var restored: Boolean? = null
        var viewOpened: Boolean? = null
        var viewData: String? = null

        var client: Any? = null
        val service: Any? = try {
            findFieldByTypeName(session.javaClass, CLIENT_CLASS)?.get(session)?.also { c ->
                client = c
            }?.let { c ->
                findFieldByTypeName(c.javaClass, SERVICE_CLASS)?.get(c)
            }
        } catch (t: Throwable) {
            error.append("service=").append(t.javaClass.simpleName).append(' ')
            null
        }

        if (service != null && serviceClass != null && callbackClass != null) {
            serviceBound = serviceClass.isInstance(service)

            // SDK 的原回调在 ExternalAppClient 上（字段声明类型是 IImageStreamCallback$Stub 子类，
            // 所以按“可赋值给接口”查找，不能按类型名精确匹配）
            val originalCallback: Any? = try {
                val c = client
                if (c == null) null
                else findFieldAssignableTo(c.javaClass, callbackClass)?.get(c)
            } catch (t: Throwable) {
                error.append("original=").append(t.javaClass.simpleName).append(' ')
                null
            }

            val probeCallback = object : IImageStreamCallback.Stub() {
                override fun onImageReceived(data: ByteArray?) {
                    probeImageCount += 1
                    diag.log("PROBE", "low-level image callback: ${data?.size ?: 0} bytes")
                }

                override fun onImageError(code: Int, message: String?) {
                    diag.log("PROBE", "low-level image error: code=$code")
                }
            }

            try {
                val register = serviceClass.getMethod(
                    "registerImageCallback",
                    callbackClass
                )
                val unregister = serviceClass.getMethod(
                    "unregisterImageCallback",
                    callbackClass
                )

                // 找不到 SDK 原回调时**不注册**：以免 unregister 把 SDK 的拍照结果通道清掉。
                // 当前 AAR 的字段形状可找到；版本升级后若找不到，探测记为不可用，主流程不受影响。
                if (originalCallback == null) {
                    error.append("originalCallback=null ")
                } else {
                    registered = runCatching { register.invoke(service, probeCallback) as? Boolean }
                        .getOrElse {
                            error.append("register=").append(it.javaClass.simpleName).append(' ')
                            null
                        }

                    if (registered == true) {
                        unregistered = runCatching { unregister.invoke(service, probeCallback) as? Boolean }
                            .getOrElse {
                                error.append("unregister=").append(it.javaClass.simpleName).append(' ')
                                null
                            }

                        // 恢复 SDK 原回调：否则后续 takePhoto 可能收不到结果
                        restored = runCatching {
                            register.invoke(service, originalCallback) as? Boolean
                        }.getOrElse {
                            error.append("restore=").append(it.javaClass.simpleName).append(' ')
                            null
                        }
                    }
                }

                viewOpened = runCatching {
                    serviceClass.getMethod("isCustomViewOpened")
                        .invoke(service) as? Boolean
                }.getOrElse {
                    error.append("isOpen=").append(it.javaClass.simpleName).append(' ')
                    null
                }

                viewData = runCatching {
                    serviceClass.getMethod("getCurrentCustomViewData")
                        .invoke(service) as? String
                }.getOrElse {
                    error.append("viewData=").append(it.javaClass.simpleName).append(' ')
                    null
                }
            } catch (t: Throwable) {
                error.append("methods=").append(t.javaClass.simpleName).append(' ')
            }
        } else if (service == null) {
            error.append("serviceUnavailable ")
        }

        return Report(
            callbackClassPresent = callbackClass != null,
            serviceClassPresent = serviceClass != null,
            registerMethodPresent = registerMethod != null,
            serviceBound = serviceBound,
            registered = registered,
            unregistered = unregistered,
            restored = restored,
            viewOpened = viewOpened,
            currentViewData = viewData,
            probeImageCount = probeImageCount,
            error = error.toString().trim().ifEmpty { null },
        )
    }

    private fun findFieldByTypeName(target: Class<*>, typeName: String): Field? =
        Companion.findFieldByTypeName(target, typeName)

    /** 找声明类型可赋值给 [base] 的字段（SDK 内部回调字段是接口的实现类，不是接口本身）。 */
    private fun findFieldAssignableTo(target: Class<*>, base: Class<*>): Field? =
        Companion.findFieldAssignableTo(target, base)

    internal companion object {
        const val CALLBACK_CLASS = "com.rokid.sprite.aiapp.externalapp.IImageStreamCallback"
        const val SERVICE_CLASS = "com.rokid.sprite.aiapp.externalapp.IMediaStreamService"
        const val CLIENT_CLASS = "com.rokid.sprite.aiapp.externalapp.example.ExternalAppClient"

        /**
         * 只读当前屏内容（P1 逐屏验收用）：不注册/不注销任何回调，不碰 SDK 的拍照通道。
         *
         * 返回 null = 拿不到服务（版本变化/会话未 Started），调用方只记“不可用”，不崩。
         */
        internal fun readView(session: CxrSession): ViewSnapshot? {
            val serviceClass = runCatching { Class.forName(SERVICE_CLASS) }.getOrNull()
                ?: return null
            val service = runCatching {
                findFieldByTypeName(session.javaClass, CLIENT_CLASS)?.get(session)?.let { client ->
                    findFieldByTypeName(client.javaClass, SERVICE_CLASS)?.get(client)
                }
            }.getOrNull() ?: return null
            if (!serviceClass.isInstance(service)) return null
            val opened = runCatching {
                serviceClass.getMethod("isCustomViewOpened").invoke(service) as? Boolean
            }.getOrNull()
            val json = runCatching {
                serviceClass.getMethod("getCurrentCustomViewData").invoke(service) as? String
            }.getOrNull()
            return ViewSnapshot(opened = opened, json = json)
        }

        fun findFieldByTypeName(target: Class<*>, typeName: String): Field? {
            var candidate: Class<*>? = target
            while (candidate != null) {
                for (field in candidate.declaredFields) {
                    if (field.type.name == typeName) {
                        runCatching { field.isAccessible = true }
                        return field
                    }
                }
                candidate = candidate.superclass
            }
            return null
        }

        fun findFieldAssignableTo(target: Class<*>, base: Class<*>): Field? {
            var candidate: Class<*>? = target
            while (candidate != null) {
                for (field in candidate.declaredFields) {
                    if (base.isAssignableFrom(field.type)) {
                        runCatching { field.isAccessible = true }
                        return field
                    }
                }
                candidate = candidate.superclass
            }
            return null
        }
    }
}
