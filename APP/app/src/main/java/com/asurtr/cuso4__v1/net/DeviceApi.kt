package com.asurtr.cuso4__v1.net

import org.json.JSONArray
import org.json.JSONObject

/**
 * 设备归属接口（`DESIGN_账号与组管理_V1.md` §7、§11 表 10~12）。
 *
 * 服务器实现（`Device.php`）：
 *  · `GET  /device/mine` ⇒ `{code, devices:[{sn, model_code, flash_bytes, fw_ver, bound_at, group_id, proof_level}]}`
 *  · `POST /device/claim`  `{sn, flash_total}` ⇒ 成功回该设备的归属信息；冲突 `3001`
 *  · `POST /device/unbind` `{sn}` ⇒ `{sn, released:true}`；非本人 `3002`
 *
 * `proof_level`：**1 = 弱证明**（当次 BLE 连接 + `0x33` 的 SN/容量与出厂库一致），
 * **2 = 强证明**（`0x34/0x35` 挑战应答，固件补上之后才有）。
 * 界面上必须**如实**显示是"设备在场"这一档，不许说成"已确权"（§7.3）。
 */
object DeviceApi {

    /** 已认领的设备 */
    data class BoundDevice(
        val sn: Long,
        val modelCode: Int?,
        val flashBytes: Long?,
        val fwVer: String?,
        val boundAtSec: Long,
        val groupId: Long?,
        val proofLevel: Int
    ) {
        /** 弱证明（现在唯一可能拿到的档位） */
        val weakProof: Boolean get() = proofLevel <= 1

        companion object {
            fun parse(json: JSONObject): BoundDevice = BoundDevice(
                sn = json.optLong("sn", 0L),
                modelCode = json.optInt("model_code", 0).takeIf { json.has("model_code") && !json.isNull("model_code") },
                flashBytes = json.optLong("flash_bytes", 0L).takeIf { it > 0 },
                fwVer = json.optString("fw_ver").takeIf { it.isNotEmpty() },
                boundAtSec = json.optLong("bound_at", 0L),
                groupId = json.optLong("group_id", 0L).takeIf { it > 0 },
                proofLevel = json.optInt("proof_level", 1)
            )
        }
    }

    data class ClaimResult(val sn: Long, val proofLevel: Int)

    suspend fun mine(client: ServerClient): List<BoundDevice> {
        val arr = client.getJson("device/mine").optJSONArray("devices") ?: JSONArray()
        val out = ArrayList<BoundDevice>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optJSONObject(i)?.let { out.add(BoundDevice.parse(it)) }
        }
        return out
    }

    /**
     * 认领设备（**前提：本机 BLE 已连上该设备**，SN 与实测容量都来自 `0x33`/`0x2E`）。
     *
     * 服务器会校验 SN 在出厂库、容量与出厂记录一致、且未被他人认领；冲突回 `3001`。
     */
    suspend fun claim(client: ServerClient, sn: Long, flashTotal: Long): ClaimResult {
        val json = client.postJson(
            "device/claim",
            JSONObject().put("sn", sn).put("flash_total", flashTotal)
        )
        return ClaimResult(
            sn = json.optLong("sn", sn),
            proofLevel = json.optInt("proof_level", 1)
        )
    }

    /** 解绑（仅归属本人；非本人回 `3002`） */
    suspend fun unbind(client: ServerClient, sn: Long) {
        client.postJson("device/unbind", JSONObject().put("sn", sn))
    }
}
