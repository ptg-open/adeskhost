package dev.adeskhost

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

internal enum class Remember(val label: String, val milliseconds: Long) {
    NEVER("Never remember", 0),
    HOUR("One hour", 3_600_000),
    DAY("One day", 86_400_000),
}

internal data class Approval(val viewer: Viewer, val expiresAt: Long)

internal class Approvals(
    private var entries: List<Approval>,
    private val save: (List<Approval>) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    @Synchronized
    fun allows(viewer: Viewer): Boolean = current().any { it.viewer == viewer }

    @Synchronized
    fun remember(viewer: Viewer, duration: Remember) {
        val existing = current().filterNot { it.viewer == viewer }
        if (duration == Remember.NEVER) {
            update(existing)
        } else {
            update(existing + Approval(viewer, now() + duration.milliseconds))
        }
    }

    @Synchronized
    fun forget(viewer: Viewer) = update(current().filterNot { it.viewer == viewer })

    @Synchronized
    fun current(): List<Approval> {
        val time = now()
        val active = entries.filter { it.expiresAt > time }
        update(active)
        return active.sortedBy { it.expiresAt }
    }

    private fun update(value: List<Approval>) {
        if (entries == value) return
        save(value)
        entries = value
    }
}

internal object ApprovalStorage {
    private var instance: Approvals? = null

    @Synchronized
    fun open(context: Context): Approvals {
        instance?.let { return it }
        val storage = context.applicationContext.getSharedPreferences("viewer_approvals", Context.MODE_PRIVATE)
        val saved = runCatching {
            val array = JSONArray(storage.getString("entries", "[]"))
            List(array.length()) { index ->
                val item = array.getJSONObject(index)
                Approval(Viewer(item.getString("username"), item.getString("ip")), item.getLong("expiresAt"))
            }
        }.getOrDefault(emptyList())

        return Approvals(saved, { entries ->
            val value = JSONArray()
            for (entry in entries) {
                value.put(JSONObject().apply {
                    put("username", entry.viewer.username)
                    put("ip", entry.viewer.ip)
                    put("expiresAt", entry.expiresAt)
                })
            }
            storage.edit().putString("entries", value.toString()).apply()
        }).also { instance = it }
    }
}
