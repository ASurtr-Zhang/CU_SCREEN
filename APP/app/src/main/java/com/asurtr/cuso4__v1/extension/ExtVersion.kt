package com.asurtr.cuso4__v1.extension

/** 扩展包 semver 比较（服务器 manifest 只给 `ver` 字符串，没给 ver_code）。纯函数，JVM 可测。 */
object ExtVersion {

    /** "1.2.3" → [1,2,3]；含非数字段或为空 ⇒ null（判不了就当"不更新"，宁可不升）。 */
    fun parse(ver: String?): List<Int>? {
        if (ver.isNullOrBlank()) return null
        val parts = ver.split('.')
        if (parts.isEmpty() || parts.size > 4) return null
        val out = ArrayList<Int>(parts.size)
        for (p in parts) {
            val n = p.trim().toIntOrNull() ?: return null
            if (n < 0) return null
            out.add(n)
        }
        return out
    }

    /** [remote] 是否比 [local] 新；任一解析失败 ⇒ false（不退化成"永远有更新"）。 */
    fun isNewer(remote: String?, local: String?): Boolean {
        val r = parse(remote) ?: return false
        val l = parse(local) ?: return false
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val a = r.getOrElse(i) { 0 }
            val b = l.getOrElse(i) { 0 }
            if (a != b) return a > b
        }
        return false
    }
}
