package com.orion.store.data

/** The most specific reason behind a failure, unwrapping linkage errors such as `ExceptionInInitializerError`, whose own
 *  message is empty and whose `cause` names the class that actually failed.
 *
 *  Kept in a file of its own on purpose: reporting why auto-detect failed must never depend on the initialisation of the
 *  classes that auto-detect itself uses, or the report would throw the same error it is trying to describe. */
fun detectFailureReason(t: Throwable): String {
    val parts = ArrayList<String>(3)
    var cur: Throwable? = t
    while (cur != null && parts.size < 3) {
        val name = cur::class.java.simpleName.ifBlank { cur::class.java.name }
        val msg = cur.message?.trim()?.takeIf { it.isNotEmpty() }?.take(80)
        parts += if (msg != null) "$name: $msg" else name
        cur = cur.cause
    }
    return parts.joinToString(" <- ")
}
